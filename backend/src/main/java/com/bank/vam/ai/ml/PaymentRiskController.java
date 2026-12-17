package com.bank.vam.ai.ml;

import com.bank.vam.dto.ApiResponse;
import com.bank.vam.entity.Corporate;
import com.bank.vam.entity.VirtualAccount;
import com.bank.vam.entity.payables.Payable;
import com.bank.vam.entity.payables.Payable.PayableStatus;
import com.bank.vam.repository.CorporateRepository;
import com.bank.vam.repository.VirtualAccountRepository;
import com.bank.vam.repository.payables.PayableRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** The AI payment risk score for screens: before a payment is submitted, on payables, and for the dashboard. */
@RestController
@RequestMapping("/api/v1/payments/risk")
@RequiredArgsConstructor
@Tag(name = "Payment risk", description = "AI risk score of outgoing payments")
public class PaymentRiskController {

    private static final List<PayableStatus> READY = List.of(PayableStatus.APPROVED, PayableStatus.SCHEDULED,
            PayableStatus.POBO_APPROVED, PayableStatus.PARTIAL);

    private final PaymentRiskService risk;
    private final VirtualAccountRepository accounts;
    private final PayableRepository payables;
    private final CorporateRepository corporates;

    /** A payment about to be submitted: the paying account (fromVaId, or ownerVaId for POBO) and the beneficiary. */
    public record ScoreRequest(UUID fromVaId, UUID ownerVaId, UUID payableId, String beneficiaryName,
                               String beneficiaryAccount, String beneficiaryCountry, BigDecimal amount, String currency) {}

    public record PayablesRequest(List<UUID> ids) {}

    public record Attention(UUID payableId, String payableNumber, UUID corporateId, String corporateName,
                            String vendorName, BigDecimal amount, String currency, LocalDate dueDate,
                            ModelVerdict verdict) {}

    @PostMapping
    @Operation(summary = "Score a payment before it is submitted (null when the model is off)")
    public ResponseEntity<ApiResponse<ModelVerdict>> score(@RequestBody ScoreRequest r) {
        UUID vaId = r.fromVaId() != null ? r.fromVaId() : r.ownerVaId();
        VirtualAccount va = vaId == null ? null : accounts.findById(vaId).orElse(null);
        UUID corporateId = va != null ? va.getCorporateId() : null;
        String currency = r.currency() != null ? r.currency() : va != null ? va.getCurrencyCode() : null;
        return ResponseEntity.ok(ApiResponse.success(risk.score(risk.intent(corporateId, r.beneficiaryName(),
                r.beneficiaryAccount(), r.beneficiaryCountry(), r.amount(), currency, r.payableId()))));
    }

    @PostMapping("/payables")
    @Operation(summary = "Score payables by id; unknown ids are left out")
    public ResponseEntity<ApiResponse<Map<UUID, ModelVerdict>>> payables(@RequestBody PayablesRequest r) {
        Map<UUID, ModelVerdict> out = new LinkedHashMap<>();
        if (r.ids() != null && risk.enabled()) {
            // ponytail: two queries per payable; a page of 50 is fine, batch the history query if pages grow.
            for (Payable p : payables.findAllById(r.ids())) {
                ModelVerdict v = risk.score(risk.forPayable(p));
                if (v != null) out.put(p.getId(), v);
            }
        }
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    @GetMapping("/attention")
    @Operation(summary = "Payables ready to pay that the AI risk check rates HIGH")
    public ResponseEntity<ApiResponse<List<Attention>>> attention(@RequestParam(required = false) UUID corporateId) {
        if (!risk.enabled()) return ResponseEntity.ok(ApiResponse.success(List.of()));
        List<Payable> ready = corporateId == null ? payables.findByStatusIn(READY)
                : payables.findByCorporateIdAndStatusIn(corporateId, READY, Pageable.unpaged()).getContent();
        Map<UUID, String> names = corporates.findAllById(ready.stream().map(Payable::getCorporateId).distinct().toList())
                .stream().collect(Collectors.toMap(Corporate::getId, Corporate::getLegalName));
        List<Attention> out = ready.stream()
                .map(p -> {
                    ModelVerdict v = risk.score(risk.forPayable(p));
                    return v == null || v.band() != ModelVerdict.Band.HIGH ? null
                            : new Attention(p.getId(), p.getPayableNumber(), p.getCorporateId(),
                            names.getOrDefault(p.getCorporateId(), "Corporate"), p.getVendorName(), p.getNetAmount(),
                            p.getCurrencyCode(), p.getDueDate(), v);
                })
                .filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparing(Attention::dueDate, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        return ResponseEntity.ok(ApiResponse.success(out));
    }
}
