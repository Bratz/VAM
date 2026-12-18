package com.bank.vam.ai.ml;

import com.bank.vam.ai.ml.ModelVerdict.Reason;
import com.bank.vam.config.MarketProfileProperties;
import com.bank.vam.entity.receivables.Receivable;
import com.bank.vam.entity.receivables.Receivable.ReceivableStatus;
import com.bank.vam.entity.receivables.Receivable.RequestToPayStatus;
import com.bank.vam.repository.receivables.ReceivablePaymentRepository;
import com.bank.vam.repository.receivables.ReceivableRepository;
import com.bank.vam.sanctions.SanctionsScreening;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Invoice AI (tasks/ml-placeholder-models-proposal.md #2): when an open receivable will probably be paid, and how
 * likely it is to be late. The score is the probability of a late payment; HIGH reads "likely late".
 *
 * <p>Simulated, built like {@link PaymentRiskService}: each factor is a true fact about the receivable and its
 * customer, weights sit on a 0.05 grid with the base half a step off it, and the noise hashed from the receivable stays
 * inside that half step, so the same facts always give the same band. Each factor also adds days to the predicted date.
 *
 * <p>Payment history is used when it exists, but most receivables have none (the demo data has one payment), so the
 * customer's other open invoices stand in for it: a payer with most of its invoices overdue today pays late.
 */
@Service
public class PaidDatePredictor {

    public static final String MODEL = "invoice-paid-date";
    public static final Set<ReceivableStatus> OPEN =
            EnumSet.of(ReceivableStatus.OPEN, ReceivableStatus.PARTIAL, ReceivableStatus.OVERDUE);

    // ponytail: hand-set weights and days; a model fitted on model_prediction outcomes replaces them.
    // Overdue (0.30) + a payer with most invoices overdue (0.25) is MEDIUM; past 30 days overdue (0.45) with that payer
    // is HIGH, as is a payer known to pay late on an overdue invoice, and anything over 90 days past due on its own.
    static final double BASE = 0.025, OVERDUE = 0.30, LONG_OVERDUE = 0.15, VERY_LONG_OVERDUE = 0.25,
            PAYER_OVERDUE = 0.25, PAYS_LATE = 0.30,
            RTP_REJECTED = 0.20, AMOUNT_SPIKE = 0.15, PARTLY_PAID = -0.10;
    static final double NOISE = 0.04;
    static final int OVERDUE_DAYS = 14, LONG_OVERDUE_DAYS = 14, VERY_LONG_OVERDUE_DAYS = 30, PAYER_OVERDUE_DAYS = 10, RTP_REJECTED_DAYS = 10,
            AMOUNT_SPIKE_DAYS = 7, PARTLY_PAID_DAYS = -5, MAX_HISTORY_DAYS = 60;

    private final MlProperties ml;
    private final ReceivableRepository receivables;
    private final ReceivablePaymentRepository payments;
    private final ModelPredictionRepository predictions;
    private final ObjectMapper json;
    Clock clock;

    public PaidDatePredictor(MlProperties ml, ReceivableRepository receivables, ReceivablePaymentRepository payments,
                             ModelPredictionRepository predictions, ObjectMapper json, MarketProfileProperties market) {
        this.ml = ml;
        this.receivables = receivables;
        this.payments = payments;
        this.predictions = predictions;
        this.json = json;
        this.clock = Clock.system(ZoneId.of(market.getDefaultTimezone()));
    }

    /** One open receivable's prediction. {@code earliest}..{@code latest} is the range phase 7's band is drawn from. */
    public record Prediction(UUID receivableId, String receivableNumber, UUID corporateId, String customerName,
                             BigDecimal outstanding, String currency, LocalDate dueDate, LocalDate predictedDate,
                             LocalDate earliest, LocalDate latest, ModelVerdict verdict) {}

    /** What is true about the receivable and its customer. */
    record Facts(long daysOverdue, int otherOpen, int otherOverdue, Double avgDaysLate, int paymentsSeen,
                 BigDecimal usualAmount, BigDecimal amountRatio, boolean partlyPaid, boolean rtpRejected) {}

    public boolean enabled() {
        return ml.enabled(MODEL);
    }

    /**
     * Every open receivable of the corporate, keyed by receivable id; empty when the model is off. Records each in
     * model_prediction at most once a day, so the outcomes can be labelled later.
     */
    public Map<UUID, Prediction> predictOpen(UUID corporateId) {
        if (!enabled() || corporateId == null) return Map.of();
        LocalDate today = LocalDate.now(clock);
        List<Receivable> all = receivables.findByCorporateId(corporateId);
        Map<String, List<Receivable>> byCustomer = all.stream().filter(r -> customerKey(r) != null)
                .collect(Collectors.groupingBy(PaidDatePredictor::customerKey));
        Map<String, List<Long>> daysLate = new HashMap<>();
        for (Object[] row : payments.paymentTimingsByCorporate(corporateId)) {
            String key = customerKey((UUID) row[0], (String) row[1]);
            if (key == null || row[3] == null) continue;
            daysLate.computeIfAbsent(key, k -> new ArrayList<>())
                    .add(ChronoUnit.DAYS.between((LocalDate) row[2], ((LocalDateTime) row[3]).toLocalDate()));
        }
        Map<UUID, Prediction> out = new LinkedHashMap<>();
        for (Receivable r : all) {
            if (!OPEN.contains(r.getStatus())) continue;
            String key = customerKey(r);
            List<Receivable> peers = key == null ? List.of(r) : byCustomer.getOrDefault(key, List.of(r));
            out.put(r.getId(), predict(r, facts(r, peers, key == null ? null : daysLate.get(key), today), today));
        }
        record(out.values(), today);
        return out;
    }

    Facts facts(Receivable r, List<Receivable> customerInvoices, List<Long> daysLate, LocalDate today) {
        long overdue = r.getDueDate() != null && today.isAfter(r.getDueDate()) ? ChronoUnit.DAYS.between(r.getDueDate(), today) : 0;
        List<Receivable> otherOpen = customerInvoices.stream()
                .filter(o -> !o.getId().equals(r.getId()) && OPEN.contains(o.getStatus())).toList();
        int otherOverdue = (int) otherOpen.stream()
                .filter(o -> o.getDueDate() != null && today.isAfter(o.getDueDate())).count();
        Double avgLate = daysLate == null || daysLate.size() < 2 ? null
                : daysLate.stream().mapToLong(Long::longValue).average().orElse(0);
        List<BigDecimal> sameCcy = customerInvoices.stream().filter(o -> Objects.equals(o.getCurrencyCode(), r.getCurrencyCode()))
                .map(Receivable::getGrossAmount).filter(Objects::nonNull).sorted().toList();
        BigDecimal median = sameCcy.size() >= 3 ? sameCcy.get(sameCcy.size() / 2) : null;
        BigDecimal ratio = median == null || median.signum() <= 0 || r.getGrossAmount() == null ? null
                : r.getGrossAmount().divide(median, 2, RoundingMode.HALF_UP);
        boolean partly = r.getPaidAmount() != null && r.getPaidAmount().signum() > 0;
        return new Facts(overdue, otherOpen.size(), otherOverdue, avgLate, daysLate == null ? 0 : daysLate.size(),
                median, ratio, partly, r.getRequestToPayStatus() == RequestToPayStatus.REJECTED);
    }

    Prediction predict(Receivable r, Facts f, LocalDate today) {
        String who = r.getCustomerName() == null || r.getCustomerName().isBlank() ? "This customer" : r.getCustomerName().trim();
        List<Reason> reasons = new ArrayList<>();
        int days = 0;
        if (f.daysOverdue() > 90) {
            reasons.add(new Reason("overdue", "Already " + f.daysOverdue() + " days past due",
                    OVERDUE + LONG_OVERDUE + VERY_LONG_OVERDUE));
            days += OVERDUE_DAYS + LONG_OVERDUE_DAYS + VERY_LONG_OVERDUE_DAYS;
        } else if (f.daysOverdue() > 30) {
            reasons.add(new Reason("overdue", "Already " + f.daysOverdue() + " days past due", OVERDUE + LONG_OVERDUE));
            days += OVERDUE_DAYS + LONG_OVERDUE_DAYS;
        } else if (f.daysOverdue() > 0) {
            reasons.add(new Reason("overdue", "Already " + f.daysOverdue() + " day" + (f.daysOverdue() == 1 ? "" : "s")
                    + " past due", OVERDUE));
            days += OVERDUE_DAYS;
        }
        if (f.otherOpen() >= 2 && f.otherOverdue() * 2 >= f.otherOpen()) {
            reasons.add(new Reason("payer_overdue", who + " has " + f.otherOverdue() + " of " + f.otherOpen()
                    + " other open invoices overdue", PAYER_OVERDUE));
            days += PAYER_OVERDUE_DAYS;
        }
        if (f.avgDaysLate() != null && f.avgDaysLate() >= 7) {
            long avg = Math.round(f.avgDaysLate());
            reasons.add(new Reason("pays_late", who + " paid " + f.paymentsSeen() + " invoices " + avg
                    + " days late on average", PAYS_LATE));
            days += (int) Math.min(avg, MAX_HISTORY_DAYS);
        }
        if (f.rtpRejected()) {
            reasons.add(new Reason("rtp_rejected", "Request to Pay was rejected", RTP_REJECTED));
            days += RTP_REJECTED_DAYS;
        }
        if (f.amountRatio() != null && f.amountRatio().compareTo(BigDecimal.valueOf(3)) >= 0) {
            reasons.add(new Reason("amount_spike", f.amountRatio().stripTrailingZeros().toPlainString() + "× "
                    + who + "'s usual invoice of " + r.getCurrencyCode() + " "
                    + f.usualAmount().setScale(2, RoundingMode.HALF_UP).toPlainString(), AMOUNT_SPIKE));
            days += AMOUNT_SPIKE_DAYS;
        }
        if (f.partlyPaid()) {
            reasons.add(new Reason("partly_paid", "Partly paid already", PARTLY_PAID));
            days += PARTLY_PAID_DAYS;
        }
        reasons.sort(Comparator.comparingDouble(Reason::weight).reversed());
        double noise = ModelVerdict.simulatedNoise(MODEL + ":" + r.getId()) - 0.5;
        double score = BASE + reasons.stream().mapToDouble(Reason::weight).sum() + noise * NOISE;
        ModelVerdict v = ModelVerdict.of(MODEL, MlProperties.SIMULATED_VERSION, score, reasons);

        days = Math.max(0, days + (int) Math.round(noise * 4));          // +-2 days
        LocalDate anchor = r.getDueDate() == null || r.getDueDate().isBefore(today) ? today : r.getDueDate();
        LocalDate predicted = anchor.plusDays(days);
        int spread = 3 + days / 2;                                       // the further out, the less sure
        LocalDate earliest = predicted.minusDays(spread).isBefore(today) ? today : predicted.minusDays(spread);
        return new Prediction(r.getId(), r.getReceivableNumber(), r.getCorporateId(), r.getCustomerName(),
                r.getOutstandingAmount(), r.getCurrencyCode(), r.getDueDate(), predicted, earliest,
                predicted.plusDays(spread), v);
    }

    private void record(java.util.Collection<Prediction> all, LocalDate today) {
        Set<UUID> done = predictions.subjectsSince(MODEL, today.atStartOfDay());
        List<ModelPrediction> rows = all.stream().filter(p -> !done.contains(p.receivableId())).map(p -> {
            ModelPrediction m = new ModelPrediction();
            m.setModel(MODEL);
            m.setModelVersion(p.verdict().version());
            m.setSubjectType("RECEIVABLE");
            m.setSubjectId(p.receivableId());
            m.setScore(BigDecimal.valueOf(p.verdict().score()).setScale(4, RoundingMode.HALF_UP));
            m.setBand(p.verdict().band());
            m.setReasons(toJson(p.verdict().reasons()));
            m.setFeatures(toJson(Map.of("dueDate", String.valueOf(p.dueDate()), "predictedDate", p.predictedDate().toString(),
                    "earliest", p.earliest().toString(), "latest", p.latest().toString())));
            return m;
        }).toList();
        if (!rows.isEmpty()) predictions.saveAll(rows);
    }

    /** The customer an invoice belongs to: its party when linked, else its name as sanctions screening normalises it. */
    static String customerKey(Receivable r) {
        return customerKey(r.getCustomerPartyId(), r.getCustomerName());
    }

    static String customerKey(UUID partyId, String name) {
        if (partyId != null) return partyId.toString();
        String k = name == null ? "" : SanctionsScreening.keyOf(name);
        return k.isEmpty() ? null : "name:" + k;
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }
}
