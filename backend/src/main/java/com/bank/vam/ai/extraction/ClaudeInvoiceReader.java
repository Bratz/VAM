package com.bank.vam.ai.extraction;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaBase64PdfSource;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.StructuredMessage;
import com.anthropic.models.beta.messages.StructuredMessageCreateParams;
import com.bank.vam.exception.BusinessException;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Base64;
import java.util.List;

/**
 * Sends one supplier invoice (PDF or image) to Claude and gets its fields back as typed structured output.
 * Nothing here decides anything: {@link InvoiceExtractionService} checks the fields and matches the supplier.
 */
@Slf4j
@Component
public class ClaudeInvoiceReader {

    static final String SYSTEM = """
            You read supplier invoices for a corporate treasury's accounts-payable team, so they can pay them.
            A wrong value can send money to the wrong place, so copy what the document shows and never infer,
            complete or correct a value. If a field is not on the document, return an empty value, empty
            evidence and low confidence.
            - value: normalised. Dates as YYYY-MM-DD. Amounts as digits with a dot for decimals, no thousands
              separators, no currency symbol. Currency as the ISO 4217 code (AED, not Dhs). IBAN and account
              number without spaces.
            - evidence: the exact text on the document the value was read from.
            - confidence: high when the text is printed clearly and labelled; medium when it is unlabelled,
              ambiguous or one of several candidates; low when it is hard to read.
            - supplierName is who issued the invoice and wants to be paid, not the customer it is addressed to.
            - netAmount is before tax, taxAmount the tax (VAT), grossAmount the total payable.
            - iban and accountNumber are the supplier's own bank details for payment.
            Set notAnInvoice to true if the document is not an invoice or bill asking for payment.""";

    public enum Confidence { HIGH, MEDIUM, LOW }

    public record ReadField(
            @JsonPropertyDescription("The normalised value, or empty if the document does not show it") String value,
            Confidence confidence,
            @JsonPropertyDescription("The exact text on the document it was read from, or empty") String evidence) {}

    public record ReadInvoice(
            ReadField supplierName, ReadField invoiceNumber, ReadField issueDate, ReadField dueDate,
            ReadField currency, ReadField netAmount, ReadField taxAmount, ReadField grossAmount,
            ReadField iban, ReadField accountNumber, ReadField bankName, ReadField bic,
            @JsonPropertyDescription("True if the document is not an invoice or bill asking for payment")
            boolean notAnInvoice) {}

    /** What was read, and which model read it (recorded, never shown: D10). */
    public record Read(ReadInvoice invoice, String model) {}

    private final String apiKey;
    private final String model;
    private volatile AnthropicClient client;

    public ClaudeInvoiceReader(@Value("${vam.ai.extraction.api-key:}") String apiKey,
                               @Value("${vam.ai.extraction.model:claude-opus-5-5}") String model) {
        this.apiKey = apiKey;
        this.model = model;
    }

    public boolean available() {
        return apiKey != null && !apiKey.isBlank();
    }

    public Read read(byte[] file, String mediaType) {
        if (!available()) {
            throw new BusinessException("Reading invoices isn't available on this server.");
        }
        StructuredMessageCreateParams<ReadInvoice> params = params(file, mediaType);
        try {
            StructuredMessage<ReadInvoice> response = client().beta().messages().create(params);
            if (response.stopReason().filter(BetaStopReason.REFUSAL::equals).isPresent()) {
                throw new BusinessException("This document couldn't be read. Enter the invoice manually.");
            }
            if (response.stopReason().filter(BetaStopReason.MAX_TOKENS::equals).isPresent()) {
                throw new BusinessException("This document is too long to read. Enter the invoice manually.");
            }
            ReadInvoice invoice = response.content().stream()
                    .flatMap(block -> block.text().stream())
                    .map(text -> text.text())
                    .findFirst()
                    .orElseThrow(() -> new BusinessException("This document couldn't be read. Enter the invoice manually."));
            return new Read(invoice, response.model().asString());
        } catch (UnauthorizedException e) {
            log.error("Invoice reading: the configured API key was rejected", e);
            throw new BusinessException("Reading invoices isn't available on this server.");
        } catch (RateLimitException e) {
            throw new BusinessException("Too many invoices are being read right now. Try again in a minute.");
        } catch (AnthropicServiceException | AnthropicIoException e) {
            log.warn("Invoice reading failed: {}", e.getMessage());
            throw new BusinessException("The invoice couldn't be read just now. Try again, or enter it manually.");
        }
    }

    /** The request, built without sending it (the SDK checks the output schema here). */
    StructuredMessageCreateParams<ReadInvoice> params(byte[] file, String mediaType) {
        String data = Base64.getEncoder().encodeToString(file);
        BetaContentBlockParam document = "application/pdf".equals(mediaType)
                ? BetaContentBlockParam.ofDocument(BetaBase64PdfSource.builder().data(data).build())
                : BetaContentBlockParam.ofImage(BetaBase64ImageSource.builder().data(data)
                        .mediaType(BetaBase64ImageSource.MediaType.of(mediaType)).build());
        return MessageCreateParams.builder()
                .model(model)
                .maxTokens(16000L)
                .thinking(BetaThinkingConfigAdaptive.builder().build())
                .system(SYSTEM)
                .addUserMessageOfContentBlockParams(List.of(document,
                        BetaContentBlockParam.ofText("Read this supplier invoice.")))
                .outputConfig(ReadInvoice.class, BetaOutputConfig.Effort.MEDIUM)
                // A refused request is retried on another model by the API rather than failing.
                .addBeta("server-side-fallback-2026-07-01")
                .fallbacksDefault()
                .build();
    }

    private AnthropicClient client() {
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    client = AnthropicOkHttpClient.builder().apiKey(apiKey).build();
                }
            }
        }
        return client;
    }
}
