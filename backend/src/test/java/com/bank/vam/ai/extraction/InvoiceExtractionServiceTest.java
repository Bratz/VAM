package com.bank.vam.ai.extraction;

import com.bank.vam.ai.extraction.ClaudeInvoiceReader.Confidence;
import com.bank.vam.ai.extraction.ClaudeInvoiceReader.ReadField;
import com.bank.vam.ai.extraction.ClaudeInvoiceReader.ReadInvoice;
import com.bank.vam.ai.extraction.InvoiceExtractionService.Extraction;
import com.bank.vam.entity.party.Party;
import com.bank.vam.entity.party.PartyBankAccount;
import com.bank.vam.exception.BusinessException;
import com.bank.vam.repository.party.PartyBankAccountRepository;
import com.bank.vam.repository.party.PartyRepository;
import com.bank.vam.service.audit.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InvoiceExtractionServiceTest {

    static final UUID CORP = UUID.randomUUID();
    static final byte[] PDF = "%PDF-1.7 an invoice".getBytes(StandardCharsets.ISO_8859_1);
    static final String ON_FILE = "GB29NWBK60161331926819";
    static final String NEW_IBAN = "AE070331234567890123456";

    ClaudeInvoiceReader reader = mock(ClaudeInvoiceReader.class);
    PartyRepository parties = mock(PartyRepository.class);
    PartyBankAccountRepository accounts = mock(PartyBankAccountRepository.class);
    AuditLogService audit = mock(AuditLogService.class);
    InvoiceExtractionService service = new InvoiceExtractionService(reader, parties, accounts, audit);

    Party northwind;
    PartyBankAccount northwindAccount;

    @BeforeEach
    void vendorOnFile() {
        northwind = Party.builder().legalName("Northwind Supplies LLC").displayName("Northwind").roles("VENDOR").build();
        northwind.setId(UUID.randomUUID());
        Party customer = Party.builder().legalName("Contoso Retail").roles("CUSTOMER").build();
        customer.setId(UUID.randomUUID());
        when(parties.findByCorporateId(CORP)).thenReturn(List.of(northwind, customer));
        northwindAccount = PartyBankAccount.builder().iban("GB29 NWBK 6016 1331 9268 19").build();
        northwindAccount.setId(UUID.randomUUID());
        when(accounts.findByPartyId(northwind.getId())).thenReturn(List.of(northwindAccount));
    }

    static ReadField hi(String v) { return new ReadField(v, Confidence.HIGH, v); }
    static ReadField none() { return new ReadField("", Confidence.LOW, ""); }

    static ReadInvoice invoice(String supplier, String iban, String net, String tax, String gross,
                               String issued, String due, String currency) {
        return new ReadInvoice(hi(supplier), hi("INV-0042"), hi(issued), hi(due), hi(currency), hi(net), hi(tax),
                hi(gross), iban == null ? none() : hi(iban), none(), hi("NatWest"), none(), false);
    }

    void reads(ReadInvoice in) {
        when(reader.read(any(), anyString())).thenReturn(new ClaudeInvoiceReader.Read(in, "claude-test"));
    }

    @Test
    void aKnownSupplierOnItsOwnAccountFillsTheForm() {
        reads(invoice("NORTHWIND SUPPLIES  LLC", "GB29 NWBK 6016 1331 9268 19", "1000.00", "50.00", "1050.00",
                "2026-12-01", "2026-12-31", "gbp"));
        Extraction x = service.extract(CORP, "inv.pdf", PDF);

        assertThat(x.partyId()).isEqualTo(northwind.getId());
        assertThat(x.partyName()).isEqualTo("Northwind");
        assertThat(x.partyBankAccountId()).isEqualTo(northwindAccount.getId());
        assertThat(x.accountWarning()).isNull();
        assertThat(x.iban().value()).isEqualTo(ON_FILE);
        assertThat(x.currency().value()).isEqualTo("GBP");
        assertThat(x.grossAmount().confidence()).isEqualTo(Confidence.HIGH);
        assertThat(x.notFound()).isEmpty();
        verify(reader).read(PDF, "application/pdf");
        verify(audit).record(eq("INVOICE_EXTRACTED"), eq("DOCUMENT"), any(), eq(CORP), contains("INV-0042"), anyMap());
    }

    @Test
    void anInvoiceAskingToBePaidIntoAnAccountNotOnFileIsFlaggedAndNotSelected() {
        reads(invoice("Northwind", NEW_IBAN, "1000", "50", "1050", "2026-12-01", "2026-12-31", "AED"));
        Extraction x = service.extract(CORP, "inv.pdf", PDF);

        assertThat(x.partyId()).isEqualTo(northwind.getId());
        assertThat(x.partyBankAccountId()).isNull();
        assertThat(x.accountWarning()).isEqualTo("This invoice asks to be paid into " + NEW_IBAN
                + ", which isn't on file for Northwind. Confirm it with the supplier through a contact you already have before adding it.");
    }

    @Test
    void whatFailsTheAppsOwnChecksIsMarkedLowWithTheReason() {
        reads(invoice("Northwind", "GB29NWBK60161331926818", "1000", "50", "1100", "2026-12-31", "2026-12-01", "Dhs"));
        Extraction x = service.extract(CORP, "inv.pdf", PDF);

        assertThat(x.iban().confidence()).isEqualTo(Confidence.LOW);
        assertThat(x.iban().note()).isEqualTo("The IBAN's check digits don't add up");
        assertThat(x.grossAmount().confidence()).isEqualTo(Confidence.LOW);
        assertThat(x.grossAmount().note()).isEqualTo("Net 1000 plus tax 50 isn't the total 1100");
        assertThat(x.dueDate().note()).isEqualTo("The due date is before the invoice date");
        assertThat(x.currency().note()).isEqualTo("DHS isn't a currency code");
    }

    @Test
    void whatCantBeParsedIsLeftBlankNotGuessed() {
        ReadInvoice in = new ReadInvoice(hi("Northwind"), none(), hi("31st of Decembr"), none(), hi("EUR"), none(),
                none(), hi("1.050,00"), none(), none(), none(), none(), false);
        reads(in);
        Extraction x = service.extract(CORP, "inv.pdf", PDF);

        assertThat(x.invoiceDate().value()).isEmpty();
        assertThat(x.invoiceDate().note()).isEqualTo("\"31st of Decembr\" couldn't be read as a date");
        assertThat(x.grossAmount().value()).isEmpty();
        assertThat(x.notFound()).containsExactly("invoice number", "invoice date", "due date", "total", "IBAN or account number");
    }

    @Test
    void anUnknownSupplierIsNeverCreated() {
        reads(invoice("Fabrikam Ltd", NEW_IBAN, "10", "0", "10", "2026-12-01", "2026-12-31", "AED"));
        Extraction x = service.extract(CORP, "inv.pdf", PDF);

        assertThat(x.partyId()).isNull();
        assertThat(x.supplierNote()).isEqualTo("No vendor named Fabrikam Ltd yet. Pick the vendor, or add it first.");
        assertThat(x.accountWarning()).isNull(); // nothing on file to compare with
        verify(parties, never()).save(any());
        verifyNoInteractions(accounts);
    }

    @Test
    void customersAreNotSuppliers() {
        reads(invoice("Contoso Retail", null, "10", "0", "10", "2026-12-01", "2026-12-31", "AED"));
        assertThat(service.extract(CORP, "inv.pdf", PDF).partyId()).isNull();
    }

    @Test
    void notAnInvoice() {
        reads(new ReadInvoice(none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none(),
                none(), true));
        assertThatThrownBy(() -> service.extract(CORP, "menu.pdf", PDF)).isInstanceOf(BusinessException.class)
                .hasMessage("This doesn't look like an invoice. Enter it manually.");
        verifyNoInteractions(audit);
    }

    @Test
    void onlyPdfsAndImagesUnder4MbAreSent() {
        assertThatThrownBy(() -> service.extract(CORP, "inv.docx", "PK\u0003\u0004".getBytes(StandardCharsets.ISO_8859_1)))
                .hasMessage("Upload the invoice as a PDF, PNG, JPEG or WebP file.");
        byte[] big = new byte[(int) InvoiceExtractionService.MAX_BYTES + 1];
        System.arraycopy(PDF, 0, big, 0, PDF.length);
        assertThatThrownBy(() -> service.extract(CORP, "big.pdf", big)).hasMessage("The file is over 4 MB. Upload a smaller copy.");
        verifyNoInteractions(reader);
        assertThat(InvoiceExtractionService.mediaTypeOf(new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10})).isEqualTo("image/png");
        assertThat(InvoiceExtractionService.mediaTypeOf(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0})).isEqualTo("image/jpeg");
    }

    @Test
    void ibanCheckDigits() {
        assertThat(InvoiceExtractionService.ibanValid(ON_FILE)).isTrue();
        assertThat(InvoiceExtractionService.ibanValid(NEW_IBAN)).isTrue();
        assertThat(InvoiceExtractionService.ibanValid("GB29NWBK60161331926818")).isFalse();
        assertThat(InvoiceExtractionService.ibanValid("12345678")).isFalse();
    }

    @Test
    void withoutAKeyNothingIsSent() {
        ClaudeInvoiceReader noKey = new ClaudeInvoiceReader("", "claude-opus-5-5");
        assertThat(noKey.available()).isFalse();
        assertThatThrownBy(() -> noKey.read(PDF, "application/pdf")).hasMessage("Reading invoices isn't available on this server.");
    }

    @Test
    void theRequestAsksForTheInvoiceFieldsAsTypedOutput() throws Exception {
        ClaudeInvoiceReader withKey = new ClaudeInvoiceReader("not-a-real-key", "claude-opus-5-5");
        String pdf = com.anthropic.core.ObjectMappers.jsonMapper()
                .writeValueAsString(withKey.params(PDF, "application/pdf").rawParams()._body());
        assertThat(pdf).contains("\"model\":\"claude-opus-5-5\"", "\"type\":\"document\"", "application/pdf",
                "\"type\":\"adaptive\"", "\"fallbacks\":\"default\"", "\"effort\":\"medium\"",
                "\"supplierName\"", "\"grossAmount\"", "\"notAnInvoice\"", "\"HIGH\"");
        String png = com.anthropic.core.ObjectMappers.jsonMapper()
                .writeValueAsString(withKey.params(new byte[]{1}, "image/png").rawParams()._body());
        assertThat(png).contains("\"type\":\"image\"", "image/png");
        assertThat(withKey.params(PDF, "application/pdf").rawParams().betas().orElseThrow().toString())
                .contains("server-side-fallback-2026-07-01");
    }
}
