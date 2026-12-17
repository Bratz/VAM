package com.bank.vam.ai.extraction;

import com.bank.vam.ai.extraction.ClaudeInvoiceReader.Confidence;
import com.bank.vam.ai.extraction.ClaudeInvoiceReader.ReadField;
import com.bank.vam.ai.extraction.ClaudeInvoiceReader.ReadInvoice;
import com.bank.vam.entity.party.Party;
import com.bank.vam.entity.party.PartyBankAccount;
import com.bank.vam.exception.BusinessException;
import com.bank.vam.repository.party.PartyBankAccountRepository;
import com.bank.vam.repository.party.PartyRepository;
import com.bank.vam.sanctions.SanctionsScreening;
import com.bank.vam.service.audit.AuditLogService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Supplier invoice in, pre-filled payable fields out (decision D7). Claude reads the document; this class checks what
 * it read, matches the supplier and its bank account to what is on file, and saves nothing: the user submits the
 * Create Payable form as before.
 */
@Service
@RequiredArgsConstructor
public class InvoiceExtractionService {

    static final long MAX_BYTES = 4L * 1024 * 1024;

    private final ClaudeInvoiceReader reader;
    private final PartyRepository parties;
    private final PartyBankAccountRepository bankAccounts;
    private final AuditLogService audit;

    /** One field as the form shows it: value (blank if not found), confidence, the text it came from, and why it is in doubt. */
    public record Field(String value, Confidence confidence, String evidence, String note) {
        static Field of(ReadField f) {
            String v = f == null || f.value() == null ? "" : f.value().trim();
            return new Field(v, v.isEmpty() ? Confidence.LOW : Objects.requireNonNullElse(f.confidence(), Confidence.LOW),
                    f == null || f.evidence() == null ? "" : f.evidence().trim(), null);
        }
        boolean found() { return !value.isEmpty(); }
        Field doubt(String why) { return new Field(value, Confidence.LOW, evidence, why); }
        Field blank(String why) { return new Field("", Confidence.LOW, evidence, why); }
    }

    public record Extraction(Field supplierName, Field invoiceNumber, Field invoiceDate, Field dueDate, Field currency,
                             Field netAmount, Field taxAmount, Field grossAmount, Field iban, Field accountNumber,
                             Field bankName, Field bic,
                             UUID partyId, String partyName, UUID partyBankAccountId,
                             String supplierNote, String accountWarning, List<String> notFound) {}

    public boolean available() {
        return reader.available();
    }

    public Extraction extract(UUID corporateId, String fileName, byte[] file) {
        if (corporateId == null) throw new BusinessException("Choose a corporate first.");
        if (file == null || file.length == 0) throw new BusinessException("The file is empty.");
        if (file.length > MAX_BYTES) throw new BusinessException("The file is over 4 MB. Upload a smaller copy.");
        String mediaType = mediaTypeOf(file);
        if (mediaType == null) throw new BusinessException("Upload the invoice as a PDF, PNG, JPEG or WebP file.");

        ClaudeInvoiceReader.Read read = reader.read(file, mediaType);
        ReadInvoice in = read.invoice();
        if (in.notAnInvoice()) throw new BusinessException("This doesn't look like an invoice. Enter it manually.");

        Field supplier = Field.of(in.supplierName());
        Field number = Field.of(in.invoiceNumber());
        Field issued = date(Field.of(in.issueDate()));
        Field due = date(Field.of(in.dueDate()));
        if (issued.found() && due.found() && LocalDate.parse(due.value()).isBefore(LocalDate.parse(issued.value()))) {
            due = due.doubt("The due date is before the invoice date");
        }
        Field currency = currency(Field.of(in.currency()));
        Field net = amount(Field.of(in.netAmount()));
        Field tax = amount(Field.of(in.taxAmount()));
        Field gross = amount(Field.of(in.grossAmount()));
        if (net.found() && tax.found() && gross.found()
                && new BigDecimal(net.value()).add(new BigDecimal(tax.value())).compareTo(new BigDecimal(gross.value())) != 0) {
            gross = gross.doubt("Net " + net.value() + " plus tax " + tax.value() + " isn't the total " + gross.value());
        }
        Field iban = Field.of(in.iban());
        iban = iban.found() ? new Field(compact(iban.value()), iban.confidence(), iban.evidence(), null) : iban;
        if (iban.found() && !ibanValid(iban.value())) iban = iban.doubt("The IBAN's check digits don't add up");
        Field account = Field.of(in.accountNumber());
        account = account.found() ? new Field(compact(account.value()), account.confidence(), account.evidence(), null) : account;
        Field bankName = Field.of(in.bankName());
        Field bic = Field.of(in.bic());

        // The supplier: one of this corporate's vendors, by name. Never created here.
        Party party = null;
        String supplierNote = null;
        if (supplier.found()) {
            String key = SanctionsScreening.keyOf(supplier.value());
            List<Party> hits = parties.findByCorporateId(corporateId).stream()
                    .filter(Party::isVendor)
                    .filter(p -> Stream.of(p.getLegalName(), p.getDisplayName(), p.getTradeName())
                            .anyMatch(n -> n != null && SanctionsScreening.keyOf(n).equals(key)))
                    .toList();
            if (hits.size() == 1) party = hits.get(0);
            else supplierNote = hits.isEmpty()
                    ? "No vendor named " + supplier.value() + " yet. Pick the vendor, or add it first."
                    : hits.size() + " vendors are named " + supplier.value() + ". Pick the right one.";
        }

        // Its bank account: only one already on file. An invoice asking to be paid elsewhere is the classic fraud.
        UUID accountId = null;
        String accountWarning = null;
        String asked = iban.found() ? iban.value() : account.found() ? account.value() : null;
        if (party != null && asked != null) {
            List<PartyBankAccount> onFile = bankAccounts.findByPartyId(party.getId());
            accountId = onFile.stream()
                    .filter(a -> asked.equalsIgnoreCase(compact(a.getIban())) || asked.equalsIgnoreCase(compact(a.getAccountNumber())))
                    .map(PartyBankAccount::getId).findFirst().orElse(null);
            if (accountId == null) {
                accountWarning = "This invoice asks to be paid into " + asked + ", which isn't on file for " + displayName(party)
                        + ". Confirm it with the supplier through a contact you already have before adding it.";
            }
        }

        Map<String, Field> fields = new LinkedHashMap<>();
        fields.put("supplier", supplier);
        fields.put("invoice number", number);
        fields.put("invoice date", issued);
        fields.put("due date", due);
        fields.put("currency", currency);
        fields.put("total", gross);
        fields.put("IBAN or account number", iban.found() ? iban : account);
        List<String> notFound = new ArrayList<>();
        fields.forEach((label, f) -> { if (!f.found()) notFound.add(label); });

        Extraction result = new Extraction(supplier, number, issued, due, currency, net, tax, gross, iban, account,
                bankName, bic, party == null ? null : party.getId(), party == null ? null : displayName(party),
                accountId, supplierNote, accountWarning, notFound);
        record(corporateId, fileName, file, read.model(), result);
        return result;
    }

    private void record(UUID corporateId, String fileName, byte[] file, String model, Extraction r) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("file", fileName);
        payload.put("model", model);
        payload.put("supplier", r.supplierName().value());
        payload.put("invoiceNumber", r.invoiceNumber().value());
        payload.put("currency", r.currency().value());
        payload.put("grossAmount", r.grossAmount().value());
        payload.put("account", r.iban().found() ? r.iban().value() : r.accountNumber().value());
        payload.put("partyId", r.partyId());
        payload.put("accountWarning", r.accountWarning());
        payload.put("lowConfidence", Stream.of(r.supplierName(), r.invoiceNumber(), r.invoiceDate(), r.dueDate(),
                r.currency(), r.grossAmount(), r.iban()).filter(f -> f.found() && f.confidence() == Confidence.LOW)
                .map(Field::value).toList());
        audit.record("INVOICE_EXTRACTED", "DOCUMENT", documentId(file), corporateId,
                "Invoice " + r.invoiceNumber().value() + " from " + r.supplierName().value() + " read from " + fileName,
                payload);
    }

    // ------------------------------------------------------------------ checks

    static String mediaTypeOf(byte[] f) {
        if (f.length >= 4 && f[0] == '%' && f[1] == 'P' && f[2] == 'D' && f[3] == 'F') return "application/pdf";
        if (f.length >= 8 && (f[0] & 0xFF) == 0x89 && f[1] == 'P' && f[2] == 'N' && f[3] == 'G') return "image/png";
        if (f.length >= 3 && (f[0] & 0xFF) == 0xFF && (f[1] & 0xFF) == 0xD8 && (f[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (f.length >= 12 && f[0] == 'R' && f[1] == 'I' && f[2] == 'F' && f[3] == 'F'
                && f[8] == 'W' && f[9] == 'E' && f[10] == 'B' && f[11] == 'P') return "image/webp";
        return null;
    }

    static boolean ibanValid(String iban) {
        if (!iban.matches("[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}")) return false;
        StringBuilder digits = new StringBuilder();
        for (char c : (iban.substring(4) + iban.substring(0, 4)).toCharArray()) {
            digits.append(Character.isDigit(c) ? String.valueOf(c) : String.valueOf(c - 'A' + 10));
        }
        return new BigInteger(digits.toString()).mod(BigInteger.valueOf(97)).intValue() == 1;
    }

    private static Field date(Field f) {
        if (!f.found()) return f;
        try {
            LocalDate.parse(f.value());
            return f;
        } catch (DateTimeParseException e) {
            return f.blank("\"" + f.evidence() + "\" couldn't be read as a date");
        }
    }

    private static Field amount(Field f) {
        if (!f.found()) return f;
        try {
            return new Field(new BigDecimal(f.value()).toPlainString(), f.confidence(), f.evidence(), null);
        } catch (NumberFormatException e) {
            return f.blank("\"" + f.evidence() + "\" couldn't be read as an amount");
        }
    }

    private static Field currency(Field f) {
        if (!f.found()) return f;
        String code = f.value().toUpperCase(Locale.ROOT);
        try {
            Currency.getInstance(code);
            return new Field(code, f.confidence(), f.evidence(), null);
        } catch (IllegalArgumentException e) {
            return f.doubt(code + " isn't a currency code");
        }
    }

    private static String compact(String s) {
        return s == null ? "" : s.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
    }

    private static String displayName(Party p) {
        return p.getDisplayName() != null && !p.getDisplayName().isBlank() ? p.getDisplayName() : p.getLegalName();
    }

    private static UUID documentId(byte[] file) {
        try {
            return UUID.nameUUIDFromBytes(MessageDigest.getInstance("SHA-256").digest(file));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every JVM has SHA-256
        }
    }
}
