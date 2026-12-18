package com.bank.vam.ai.ml;

import com.bank.vam.ai.ml.PaidDatePredictor.Prediction;
import com.bank.vam.dto.ApiResponse;
import com.bank.vam.entity.Corporate;
import com.bank.vam.entity.receivables.Receivable;
import com.bank.vam.repository.CorporateRepository;
import com.bank.vam.repository.receivables.ReceivableRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Invoice AI for screens: the predicted paid date of every open receivable, and the likely-late ones for the dashboard. */
@RestController
@RequestMapping("/api/v1/receivables/paid-date")
@RequiredArgsConstructor
@Tag(name = "Invoice AI", description = "Predicted paid date of open receivables")
public class PaidDateController {

    private static final int ATTENTION_LIMIT = 10;

    private final PaidDatePredictor predictor;
    private final ReceivableRepository receivables;
    private final CorporateRepository corporates;

    public record Attention(Prediction prediction, String corporateName) {}

    @GetMapping
    @Operation(summary = "Predicted paid date of every open receivable of a corporate, by receivable id")
    public ResponseEntity<ApiResponse<Map<UUID, Prediction>>> forCorporate(@RequestParam UUID corporateId) {
        return ResponseEntity.ok(ApiResponse.success(predictor.predictOpen(corporateId)));
    }

    @GetMapping("/attention")
    @Operation(summary = "Open receivables the AI expects to be paid late, largest outstanding first")
    public ResponseEntity<ApiResponse<List<Attention>>> attention(@RequestParam(required = false) UUID corporateId) {
        if (!predictor.enabled()) return ResponseEntity.ok(ApiResponse.success(List.of()));
        List<UUID> corporateIds = corporateId != null ? List.of(corporateId)
                : receivables.findByStatusIn(List.copyOf(PaidDatePredictor.OPEN)).stream()
                .map(Receivable::getCorporateId).filter(java.util.Objects::nonNull).distinct().toList();
        Map<UUID, String> names = corporates.findAllById(corporateIds).stream()
                .collect(Collectors.toMap(Corporate::getId, Corporate::getLegalName));
        List<Attention> out = new ArrayList<>();
        for (UUID c : corporateIds) {
            predictor.predictOpen(c).values().stream()
                    .filter(p -> p.verdict().band() == ModelVerdict.Band.HIGH)
                    .forEach(p -> out.add(new Attention(p, names.getOrDefault(c, "Corporate"))));
        }
        // ponytail: compares amounts across currencies as numbers; convert to one currency if the list mixes them.
        out.sort(Comparator.comparing((Attention a) -> a.prediction().outstanding(),
                Comparator.nullsLast(Comparator.<BigDecimal>reverseOrder())));
        return ResponseEntity.ok(ApiResponse.success(out.stream().limit(ATTENTION_LIMIT).toList()));
    }
}
