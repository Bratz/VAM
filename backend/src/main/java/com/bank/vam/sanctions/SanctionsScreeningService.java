package com.bank.vam.sanctions;

import com.bank.vam.entity.party.Party;
import com.bank.vam.exception.BusinessException;
import com.bank.vam.sanctions.SanctionsScreening.Outcome;
import com.bank.vam.service.audit.AuditLogService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Screens names against World-Check One (decisions D1-D5, tasks/ml-placeholder-models-proposal.md):
 * <ul>
 *   <li>a party when it is created and when its country changes, and on "Re-screen";</li>
 *   <li>the beneficiary of every outgoing payment, before any money moves ({@link #checkBeforePayment}). A CLEAR
 *       or FALSE_POSITIVE result is reused for {@code clear-valid-hours}; anything else is screened again.</li>
 * </ul>
 * A possible or confirmed match blocks the payment outright (D3), and so does a World-Check that cannot be reached
 * (fail closed). Matches are resolved in World-Check itself, never in Aperture (D4): the next screen reads the
 * resolution back.
 *
 * <p>Each name has one World-Check case, kept in {@link SanctionsScreening}, so a resolution made on it is seen by
 * every later payment. The record and its audit entry are written in their own transaction, so a blocked payment's
 * rollback does not erase the evidence of why it was blocked. That transaction never touches {@code parties}: the
 * caller may hold that row's lock (an update in progress), and waiting on its own lock would hang. Party status is
 * set by {@code PartyService} in its own transaction.
 */
@Slf4j
@Service
public class SanctionsScreeningService {

    private final WorldCheckProperties props;
    private final WorldCheckClient worldCheck;
    private final SanctionsScreeningRepository screenings;
    private final AuditLogService audit;
    private final ObjectMapper json;
    private final TransactionTemplate own;

    public SanctionsScreeningService(WorldCheckProperties props, WorldCheckClient worldCheck,
                                     SanctionsScreeningRepository screenings, AuditLogService audit,
                                     ObjectMapper json, PlatformTransactionManager tm) {
        this.props = props;
        this.worldCheck = worldCheck;
        this.screenings = screenings;
        this.audit = audit;
        this.json = json;
        this.own = new TransactionTemplate(tm);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public boolean configured() {
        return props.configured();
    }

    /**
     * Refuses the payment unless {@code beneficiaryName} screens clear. Does nothing when screening is not
     * configured, which is how payments ran before this existed.
     */
    public void checkBeforePayment(String beneficiaryName) {
        if (!configured()) return;
        if (beneficiaryName == null || beneficiaryName.isBlank()) {
            throw new BusinessException("Payment blocked: the beneficiary has no name, so it cannot be screened for "
                    + "sanctions. Add the beneficiary's name and resubmit.");
        }
        // ponytail: a payment does not say whether its beneficiary is a person or a company; World-Check matches
        // names either way. Pass the party's type here if payments ever carry it.
        SanctionsScreening s = screen(beneficiaryName, "ORGANISATION", false);
        switch (s.getOutcome()) {
            case POTENTIAL_MATCH -> throw new BusinessException("Payment blocked: sanctions review. "
                    + beneficiaryName + " has a possible match in World-Check (case " + s.getCaseSystemId()
                    + "). Resolve it in World-Check, then resubmit the payment.");
            case CONFIRMED_MATCH -> throw new BusinessException("Payment blocked: " + beneficiaryName
                    + " is a confirmed sanctions match in World-Check (case " + s.getCaseSystemId() + ").");
            case UNAVAILABLE -> throw new BusinessException("Payment blocked: sanctions screening is unavailable, so "
                    + beneficiaryName + " could not be checked. Try again shortly.");
            default -> { /* CLEAR, FALSE_POSITIVE */ }
        }
    }

    /**
     * Screens {@code name} and records the result; {@code null} when screening is not configured. Without
     * {@code force}, a recent CLEAR or FALSE_POSITIVE is returned as it is.
     *
     * @param entityType World-Check's INDIVIDUAL or ORGANISATION
     */
    public SanctionsScreening screen(String name, String entityType, boolean force) {
        if (!configured()) return null;
        String key = SanctionsScreening.keyOf(name);
        SanctionsScreening existing = screenings.findBySubjectKey(key).orElse(null);
        if (!force && existing != null && !existing.getOutcome().blocksPayment()
                && existing.getCheckedAt().isAfter(LocalDateTime.now().minusHours(props.getClearValidHours()))) {
            return existing;
        }

        Outcome outcome;
        String caseSystemId = existing != null ? existing.getCaseSystemId() : null;
        List<WorldCheckClient.Result> results = List.of();
        String error = null;
        try {
            WorldCheckClient.Case c = caseSystemId != null
                    ? worldCheck.rescreen(caseSystemId)
                    : worldCheck.createAndScreen(caseIdFor(key), name.trim(), entityType);
            if (c == null) throw new IllegalStateException("World-Check returned no case");
            if (c.caseSystemId() != null) caseSystemId = c.caseSystemId();
            results = c.results();
            outcome = classify(results);
        } catch (RuntimeException e) {
            log.warn("World-Check screening of '{}' failed: {}", name, e.getMessage());
            outcome = Outcome.UNAVAILABLE;
            error = abbreviate(e.getMessage());
        }

        Outcome finalOutcome = outcome;
        String finalCase = caseSystemId;
        String matches = toJson(results);
        String finalError = error;
        return own.execute(tx -> {
            SanctionsScreening row = screenings.findBySubjectKey(key).orElseGet(SanctionsScreening::new);
            row.setSubjectKey(key);
            row.setName(name.trim());
            row.setCaseSystemId(finalCase);
            row.setOutcome(finalOutcome);
            row.setMatches(matches);
            row.setError(finalError);
            row.setCheckedAt(LocalDateTime.now());
            row = screenings.save(row);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("name", row.getName());
            payload.put("outcome", finalOutcome.name());
            payload.put("worldCheckCase", finalCase);
            payload.put("matches", row.getMatches());
            if (finalError != null) payload.put("error", finalError);
            audit.record("SANCTIONS_SCREENED", "SANCTIONS_SCREENING", row.getId(),
                    "World-Check screened " + row.getName() + ": " + finalOutcome, payload);
            return row;
        });
    }

    /** The party status a screening outcome means; {@code null} for UNAVAILABLE (leave the party as it was). */
    public static Party.SanctionsStatus partyStatus(Outcome outcome) {
        return switch (outcome) {
            case CLEAR -> Party.SanctionsStatus.CLEAR;
            case FALSE_POSITIVE -> Party.SanctionsStatus.FALSE_POSITIVE;
            case POTENTIAL_MATCH -> Party.SanctionsStatus.POTENTIAL_MATCH;
            case CONFIRMED_MATCH -> Party.SanctionsStatus.CONFIRMED_MATCH;
            case UNAVAILABLE -> null;
        };
    }

    public List<WorldCheckClient.Result> matchesOf(SanctionsScreening s) {
        if (s == null || s.getMatches() == null) return List.of();
        try {
            return List.of(json.readValue(s.getMatches(), WorldCheckClient.Result[].class));
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    /**
     * No results: CLEAR. Any POSITIVE resolution: CONFIRMED_MATCH. Any result unresolved, or resolved POSSIBLE or
     * UNSPECIFIED: POTENTIAL_MATCH. Every result resolved FALSE: FALSE_POSITIVE. Match strength is not consulted: a
     * WEAK match still needs someone to rule it out in World-Check.
     */
    Outcome classify(List<WorldCheckClient.Result> results) {
        if (results.isEmpty()) return Outcome.CLEAR;
        boolean open = false;
        for (WorldCheckClient.Result r : results) {
            String type = r.resolution() == null ? null : worldCheck.statusType(r.resolution().statusId());
            if ("POSITIVE".equals(type)) return Outcome.CONFIRMED_MATCH;
            if (!"FALSE".equals(type)) open = true;
        }
        return open ? Outcome.POTENTIAL_MATCH : Outcome.FALSE_POSITIVE;
    }

    /** Our case id for a name: stable, so the same name never opens a second case. */
    static String caseIdFor(String key) {
        return "APT-" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    private String toJson(List<WorldCheckClient.Result> results) {
        try {
            return json.writeValueAsString(results);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }

    private static String abbreviate(String s) {
        if (s == null) return "World-Check call failed";
        return s.length() <= 500 ? s : s.substring(0, 497) + "...";
    }
}
