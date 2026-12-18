package com.bank.vam.ai.ml;

import com.bank.vam.ai.ml.ModelVerdict.Band;
import com.bank.vam.ai.ml.ModelVerdict.Reason;
import com.bank.vam.config.MarketProfileProperties;
import com.bank.vam.entity.party.Party;
import com.bank.vam.entity.party.PartyBankAccount;
import com.bank.vam.entity.payables.Payable;
import com.bank.vam.exception.BusinessException;
import com.bank.vam.repository.party.PartyBankAccountRepository;
import com.bank.vam.repository.party.PartyRepository;
import com.bank.vam.repository.payables.PayableRepository;
import com.bank.vam.sanctions.SanctionsScreening;
import com.bank.vam.service.audit.AuditLogService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Payment risk score (decision D6, tasks/ml-placeholder-models-proposal.md #1): a fraud and anomaly score on every
 * outgoing payment before it executes, called beside the sanctions check in the three payment methods.
 *
 * <p>Simulated: each factor is a true fact about the payment read from this corporate's own records, the score is a
 * weighted sum of the factors present plus a little noise hashed from the payment, so the same payment always scores
 * the same. A real model replaces {@link #verdict} later (vam.ml.models.payment-risk.base-url) and keeps the rest.
 *
 * <p>A HIGH score does not block: it needs a note from the person releasing the payment, kept in the audit trail.
 */
@Service
public class PaymentRiskService {

    public static final String MODEL = "payment-risk";

    // ponytail: hand-set weights; a trained model's coefficients replace them (see the class doc).
    // Weights are multiples of 0.05, like the band cut-offs (0.4, 0.7); the base sits half a step off that grid and
    // the noise stays inside the half step, so noise moves the number but never the band: the same facts always
    // give the same band. First payment + round amount (most new payables) is 0.30, LOW; a known supplier on a new
    // account is 0.40, MEDIUM, and 0.70 with a recently changed account, HIGH.
    static final double BASE = 0.025;
    static final double NEW_ACCOUNT = 0.40, ACCOUNT_CHANGED = 0.30, FIRST_PAYMENT = 0.20, AMOUNT_SPIKE = 0.25,
            UNUSUAL_COUNTRY = 0.20, VELOCITY = 0.20, ROUND_AMOUNT = 0.10, OUT_OF_HOURS = 0.10;
    static final double NOISE = 0.04;   // the whole spread, so +-0.02, inside the 0.025 half step

    private final MlProperties ml;
    private final PaymentRiskQueries queries;
    private final PayableRepository payables;
    private final PartyRepository parties;
    private final PartyBankAccountRepository bankAccounts;
    private final ModelPredictionRepository predictions;
    private final AuditLogService audit;
    private final ObjectMapper json;
    /** The deployment's local time (market profile), so "out of hours" means Dubai's hours on vam-five, not UTC's. */
    Clock clock;
    Set<DayOfWeek> weekend;

    public PaymentRiskService(MlProperties ml, PaymentRiskQueries queries, PayableRepository payables,
                              PartyRepository parties, PartyBankAccountRepository bankAccounts,
                              ModelPredictionRepository predictions, AuditLogService audit, ObjectMapper json,
                              MarketProfileProperties market) {
        this.ml = ml;
        this.queries = queries;
        this.payables = payables;
        this.parties = parties;
        this.bankAccounts = bankAccounts;
        this.predictions = predictions;
        this.audit = audit;
        this.json = json;
        this.clock = Clock.system(ZoneId.of(market.getDefaultTimezone()));
        this.weekend = market.getActiveWeekend() == com.bank.vam.config.MarketProfile.Weekend.SAT_SUN
                ? Set.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) : Set.of(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY);
    }

    /**
     * What is about to be paid. {@code accountChangedAt}: when the supplier's bank account was last added or changed
     * (payables only; null when unknown). {@code payableId} is the subject when present.
     */
    public record Intent(UUID corporateId, String beneficiaryName, String beneficiaryAccount, String beneficiaryCountry,
                         BigDecimal amount, String currency, UUID payableId, LocalDateTime accountChangedAt) {

        String key() {
            return payableId != null ? payableId.toString()
                    : String.join("|", String.valueOf(corporateId), SanctionsScreening.keyOf(beneficiaryName),
                    normAccount(beneficiaryAccount), amount == null ? "" : amount.stripTrailingZeros().toPlainString(),
                    String.valueOf(currency));
        }
    }

    public boolean enabled() {
        return ml.enabled(MODEL);
    }

    /** The payment as it will be paid: a payable's own figures when it is one, otherwise the request's. */
    public Intent intent(UUID corporateId, String name, String account, String country, BigDecimal amount,
                         String currency, UUID payableId) {
        if (payableId != null) {
            Payable p = payables.findById(payableId).orElse(null);
            if (p != null) return forPayable(p);
        }
        return new Intent(corporateId, name, account, country, amount, currency, null, null);
    }

    public Intent forPayable(Payable p) {
        PartyBankAccount a = p.getPartyBankAccountId() == null ? null
                : bankAccounts.findById(p.getPartyBankAccountId()).orElse(null);
        String account = a != null ? (a.getIban() != null && !a.getIban().isBlank() ? a.getIban() : a.getAccountNumber())
                : p.getVendorAccount();
        UUID partyId = p.getPartyId() != null ? p.getPartyId() : p.getVendorId();
        String country = partyId == null ? null : parties.findById(partyId).map(Party::getCountry).orElse(null);
        LocalDateTime changed = a == null ? null : a.getUpdatedAt() != null ? a.getUpdatedAt() : a.getCreatedAt();
        return new Intent(p.getCorporateId(), p.getVendorName(), account, country, p.getNetAmount(), p.getCurrencyCode(),
                p.getId(), changed);
    }

    /** The score for {@code intent}, or null when the model is switched off. Reads only; records nothing. */
    public ModelVerdict score(Intent intent) {
        if (!enabled() || intent.corporateId() == null) return null;
        return verdict(intent, facts(intent));
    }

    /**
     * Scores the payment and records the prediction. HIGH without a note is refused before any money moves; HIGH with
     * one goes ahead and the note is audited. Runs in the payment's transaction, so a payment that fails later leaves
     * no prediction behind.
     */
    public ModelVerdict checkBeforePayment(Intent intent, String riskNote) {
        ModelVerdict v = score(intent);
        if (v == null) return null;
        boolean noted = riskNote != null && !riskNote.isBlank();
        if (v.band() == Band.HIGH && !noted) {
            throw new BusinessException("Payment needs a note: the AI risk check rated this payment to "
                    + intent.beneficiaryName() + " high (" + v.reasons().stream().map(Reason::detail)
                    .collect(Collectors.joining("; ")) + "). Add a note saying why it is safe to pay, then resubmit.");
        }
        UUID subject = intent.payableId() != null ? intent.payableId()
                : UUID.nameUUIDFromBytes(intent.key().getBytes(StandardCharsets.UTF_8));
        ModelPrediction p = new ModelPrediction();
        p.setModel(MODEL);
        p.setModelVersion(v.version());
        p.setSubjectType(intent.payableId() != null ? "PAYABLE" : "PAYMENT");
        p.setSubjectId(subject);
        p.setScore(BigDecimal.valueOf(v.score()).setScale(4, RoundingMode.HALF_UP));
        p.setBand(v.band());
        p.setReasons(toJson(v.reasons()));
        p.setOutcome(noted && v.band() == Band.HIGH ? "RELEASED_WITH_NOTE" : "RELEASED");
        p.setOutcomeAt(LocalDateTime.now(clock));
        predictions.save(p);
        if (noted && v.band() == Band.HIGH) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("beneficiary", intent.beneficiaryName());
            payload.put("amount", intent.amount());
            payload.put("currency", intent.currency());
            payload.put("score", v.score());
            payload.put("reasons", v.reasons().stream().map(Reason::detail).toList());
            payload.put("note", riskNote.trim());
            audit.record("PAYMENT_RISK_NOTE", p.getSubjectType(), subject, intent.corporateId(),
                    "High-risk payment to " + intent.beneficiaryName() + " released with a note: " + riskNote.trim(),
                    payload);
        }
        return v;
    }

    // ------------------------------------------------------------------ facts and the score

    /** What is true about the payment; each null or false means the factor is absent. */
    record Facts(int pastPayments, boolean newAccount, Long accountChangedDaysAgo, BigDecimal usualAmount,
                 BigDecimal amountRatio, boolean round, boolean unusualCountry, int last24h, LocalDateTime now) {}

    Facts facts(Intent in) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<PaymentRiskQueries.PastPayment> past = in.beneficiaryName() == null ? List.of()
                : queries.paymentsTo(in.corporateId(), SanctionsScreening.keyOf(in.beneficiaryName()));

        String account = normAccount(in.beneficiaryAccount());
        boolean newAccount = !past.isEmpty() && !account.isEmpty()
                && past.stream().map(pp -> normAccount(pp.getAccount())).noneMatch(account::equals);

        Long changedDaysAgo = in.accountChangedAt() == null ? null
                : Duration.between(in.accountChangedAt(), now).toDays();

        List<BigDecimal> sameCcy = past.stream().filter(pp -> Objects.equals(pp.getCurrency(), in.currency()))
                .map(PaymentRiskQueries.PastPayment::getAmount).filter(Objects::nonNull).sorted().toList();
        BigDecimal median = sameCcy.size() >= 3 ? sameCcy.get(sameCcy.size() / 2) : null;
        BigDecimal ratio = median == null || median.signum() <= 0 || in.amount() == null ? null
                : in.amount().divide(median, 2, RoundingMode.HALF_UP);

        boolean round = in.amount() != null && in.amount().compareTo(BigDecimal.valueOf(10_000)) >= 0
                && in.amount().remainder(BigDecimal.valueOf(1_000)).signum() == 0;

        Set<String> known = Set.copyOf(queries.knownCountries(in.corporateId(), SanctionsScreening.keyOf(in.beneficiaryName())));
        boolean unusual = in.beneficiaryCountry() != null && !in.beneficiaryCountry().isBlank() && !known.isEmpty()
                && !known.contains(in.beneficiaryCountry().trim().toUpperCase(Locale.ROOT));

        int last24h = (int) past.stream().filter(pp -> pp.getAt() != null && pp.getAt().isAfter(now.minusHours(24))).count();

        return new Facts(past.size(), newAccount, changedDaysAgo, median, ratio, round, unusual, last24h, now);
    }

    ModelVerdict verdict(Intent in, Facts f) {
        String who = in.beneficiaryName() == null ? "this beneficiary" : in.beneficiaryName().trim();
        List<Reason> r = new ArrayList<>();
        if (f.pastPayments() == 0) {
            r.add(new Reason("first_payment", "First payment to " + who, FIRST_PAYMENT));
        }
        if (f.newAccount()) {
            r.add(new Reason("new_account", "Paid " + f.pastPayments() + " time" + (f.pastPayments() == 1 ? "" : "s")
                    + " before, never to this account", NEW_ACCOUNT));
        }
        if (f.accountChangedDaysAgo() != null && f.accountChangedDaysAgo() <= 30) {
            r.add(new Reason("account_changed", "Bank account added or changed "
                    + (f.accountChangedDaysAgo() == 0 ? "today" : f.accountChangedDaysAgo() + " days ago"), ACCOUNT_CHANGED));
        }
        if (f.amountRatio() != null && f.amountRatio().compareTo(BigDecimal.valueOf(3)) >= 0) {
            r.add(new Reason("amount_spike", f.amountRatio().stripTrailingZeros().toPlainString() + "× the usual "
                    + in.currency() + " " + f.usualAmount().setScale(2, RoundingMode.HALF_UP).toPlainString(), AMOUNT_SPIKE));
        }
        if (f.unusualCountry()) {
            r.add(new Reason("unusual_country", "No entity or counterparty of this corporate is in "
                    + in.beneficiaryCountry().trim().toUpperCase(Locale.ROOT), UNUSUAL_COUNTRY));
        }
        if (f.last24h() >= 2) {
            r.add(new Reason("velocity", f.last24h() + " payments to " + who + " in the last 24 hours", VELOCITY));
        }
        if (f.round()) {
            r.add(new Reason("round_amount", "Round amount", ROUND_AMOUNT));
        }
        // ponytail: 07:00-19:00 local on working days for every market; per-corporate hours if one asks.
        if (weekend.contains(f.now().getDayOfWeek()) || f.now().getHour() < 7 || f.now().getHour() >= 19) {
            r.add(new Reason("out_of_hours", "Released outside business hours", OUT_OF_HOURS));
        }
        r.sort(Comparator.comparingDouble(Reason::weight).reversed());
        double score = BASE + r.stream().mapToDouble(Reason::weight).sum()
                + (ModelVerdict.simulatedNoise(MODEL + ":" + in.key()) - 0.5) * NOISE;
        return ModelVerdict.of(MODEL, MlProperties.SIMULATED_VERSION, score, r);
    }

    private static String normAccount(String a) {
        return a == null ? "" : a.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }
}
