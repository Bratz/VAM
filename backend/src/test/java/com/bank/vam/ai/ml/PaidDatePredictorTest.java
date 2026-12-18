package com.bank.vam.ai.ml;

import com.bank.vam.ai.ml.ModelVerdict.Band;
import com.bank.vam.ai.ml.ModelVerdict.Reason;
import com.bank.vam.ai.ml.PaidDatePredictor.Prediction;
import com.bank.vam.config.MarketProfileProperties;
import com.bank.vam.entity.receivables.Receivable;
import com.bank.vam.entity.receivables.Receivable.ReceivableStatus;
import com.bank.vam.entity.receivables.Receivable.RequestToPayStatus;
import com.bank.vam.repository.receivables.ReceivablePaymentRepository;
import com.bank.vam.repository.receivables.ReceivableRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PaidDatePredictorTest {

    static final UUID CORP = UUID.randomUUID();
    static final UUID ACME = UUID.randomUUID();
    static final LocalDate TODAY = LocalDate.of(2026, 12, 17);

    final ReceivableRepository receivables = mock(ReceivableRepository.class);
    final ReceivablePaymentRepository payments = mock(ReceivablePaymentRepository.class);
    final ModelPredictionRepository predictions = mock(ModelPredictionRepository.class);
    final List<Receivable> book = new ArrayList<>();
    final List<Object[]> timings = new ArrayList<>();
    PaidDatePredictor predictor;

    @BeforeEach
    void setUp() {
        MarketProfileProperties market = mock(MarketProfileProperties.class);
        when(market.getDefaultTimezone()).thenReturn("Asia/Dubai");
        predictor = new PaidDatePredictor(new MlProperties(), receivables, payments, predictions, new ObjectMapper(), market);
        predictor.clock = Clock.fixed(TODAY.atTime(10, 0).atZone(ZoneId.of("Asia/Dubai")).toInstant(), ZoneId.of("Asia/Dubai"));
        when(receivables.findByCorporateId(CORP)).thenReturn(book);
        when(payments.paymentTimingsByCorporate(CORP)).thenReturn(timings);
        when(predictions.subjectsSince(eq(PaidDatePredictor.MODEL), any())).thenReturn(Set.of());
    }

    Receivable invoice(UUID party, String customer, ReceivableStatus status, LocalDate due, String gross) {
        Receivable r = Receivable.builder().corporateId(CORP).customerPartyId(party).customerName(customer)
                .status(status).dueDate(due).currencyCode("AED").grossAmount(new BigDecimal(gross))
                .outstandingAmount(new BigDecimal(gross)).paidAmount(BigDecimal.ZERO)
                .receivableNumber("INV-" + (book.size() + 1)).build();
        r.setId(UUID.randomUUID());
        book.add(r);
        return r;
    }

    Prediction of(Receivable r) {
        return predictor.predictOpen(CORP).get(r.getId());
    }

    static List<String> factors(Prediction p) {
        return p.verdict().reasons().stream().map(Reason::factor).toList();
    }

    @Test
    void anInvoiceNotYetDueWithNothingAgainstItIsExpectedAroundItsDueDate() {
        Receivable r = invoice(ACME, "Acme Trading", ReceivableStatus.OPEN, TODAY.plusDays(20), "1000");
        Prediction p = of(r);
        assertThat(p.verdict().band()).isEqualTo(Band.LOW);
        assertThat(p.verdict().reasons()).isEmpty();
        assertThat(p.predictedDate()).isBetween(TODAY.plusDays(20), TODAY.plusDays(22));
        assertThat(p.earliest()).isBeforeOrEqualTo(p.predictedDate());
        assertThat(p.latest()).isAfter(p.predictedDate());
    }

    @Test
    void longOverdueFromAPayerWithMostInvoicesOverdueIsLikelyLate() {
        Receivable r = invoice(ACME, "Acme Trading", ReceivableStatus.OVERDUE, TODAY.minusDays(45), "1000");
        invoice(ACME, "Acme Trading", ReceivableStatus.OVERDUE, TODAY.minusDays(10), "1000");
        invoice(ACME, "Acme Trading", ReceivableStatus.OPEN, TODAY.minusDays(2), "1000");
        invoice(ACME, "Acme Trading", ReceivableStatus.OPEN, TODAY.plusDays(5), "1000");
        Prediction p = of(r);
        assertThat(p.verdict().band()).isEqualTo(Band.HIGH);
        assertThat(p.verdict().reasons()).extracting(Reason::detail)
                .containsExactly("Already 45 days past due", "Acme Trading has 2 of 3 other open invoices overdue");
        // overdue: from today, 28 + 10 days, +-2
        assertThat(p.predictedDate()).isBetween(TODAY.plusDays(36), TODAY.plusDays(40));
    }

    @Test
    void recentlyOverdueAloneIsNotYetLikelyLate() {
        Receivable r = invoice(ACME, "Acme Trading", ReceivableStatus.OVERDUE, TODAY.minusDays(5), "1000");
        Prediction p = of(r);
        assertThat(p.verdict().band()).isEqualTo(Band.LOW);   // 0.325: overdue alone doesn't make it likely late
        assertThat(factors(p)).containsExactly("overdue");
        assertThat(p.predictedDate()).isAfter(TODAY.plusDays(10));
    }

    @Test
    void overThreeMonthsPastDueIsLikelyLateOnItsOwn() {
        Receivable r = invoice(null, null, ReceivableStatus.OVERDUE, TODAY.minusDays(165), "1000");
        Prediction p = of(r);
        assertThat(p.verdict().band()).isEqualTo(Band.HIGH);
        assertThat(p.verdict().reasons()).extracting(Reason::detail).containsExactly("Already 165 days past due");
        assertThat(p.predictedDate()).isBetween(TODAY.plusDays(56), TODAY.plusDays(60));
    }

    @Test
    void realHistoryIsUsedWhenThereIsEnough() {
        Receivable r = invoice(ACME, "Acme Trading", ReceivableStatus.OPEN, TODAY.plusDays(10), "1000");
        timings.add(new Object[]{ACME, "Acme Trading", TODAY.minusDays(60), TODAY.minusDays(40).atTime(9, 0)});
        timings.add(new Object[]{ACME, "Acme Trading", TODAY.minusDays(30), TODAY.minusDays(10).atTime(9, 0)});
        Prediction p = of(r);
        assertThat(p.verdict().reasons()).extracting(Reason::detail)
                .containsExactly("Acme Trading paid 2 invoices 20 days late on average");
        assertThat(p.predictedDate()).isBetween(TODAY.plusDays(28), TODAY.plusDays(32));

        timings.remove(1);   // one payment is not a pattern
        assertThat(factors(of(r))).isEmpty();
    }

    @Test
    void customersWithoutAPartyAreGroupedByName() {
        Receivable r = invoice(null, "Gulf  Retail ", ReceivableStatus.OPEN, TODAY.plusDays(3), "1000");
        invoice(null, "GULF RETAIL", ReceivableStatus.OVERDUE, TODAY.minusDays(9), "1000");
        invoice(null, "gulf retail", ReceivableStatus.OVERDUE, TODAY.minusDays(4), "1000");
        assertThat(factors(of(r))).containsExactly("payer_overdue");
    }

    @Test
    void partPaymentBringsItForwardAndOtherFactsPushItBack() {
        Receivable spike = invoice(ACME, "Acme", ReceivableStatus.OPEN, TODAY.plusDays(10), "9000");
        invoice(ACME, "Acme", ReceivableStatus.PAID, TODAY.minusDays(60), "1000");
        invoice(ACME, "Acme", ReceivableStatus.PAID, TODAY.minusDays(30), "1000");
        spike.setRequestToPayStatus(RequestToPayStatus.REJECTED);
        Prediction p = of(spike);
        assertThat(factors(p)).containsExactly("rtp_rejected", "amount_spike");
        assertThat(p.predictedDate()).isAfter(TODAY.plusDays(10 + 14));

        spike.setPaidAmount(new BigDecimal("4000"));
        spike.setStatus(ReceivableStatus.PARTIAL);
        Prediction partly = of(spike);
        assertThat(factors(partly)).endsWith("partly_paid");
        assertThat(partly.predictedDate()).isBefore(p.predictedDate());
    }

    @Test
    void closedReceivablesGetNothingAndEachOpenOneIsRecordedOnceADay() {
        invoice(ACME, "Acme", ReceivableStatus.PAID, TODAY.minusDays(5), "1000");
        invoice(ACME, "Acme", ReceivableStatus.CANCELLED, TODAY.minusDays(5), "1000");
        Receivable open = invoice(ACME, "Acme", ReceivableStatus.OPEN, TODAY.plusDays(5), "1000");
        Receivable seen = invoice(ACME, "Acme", ReceivableStatus.OPEN, TODAY.plusDays(6), "1000");
        when(predictions.subjectsSince(eq(PaidDatePredictor.MODEL), eq(TODAY.atStartOfDay()))).thenReturn(Set.of(seen.getId()));

        assertThat(predictor.predictOpen(CORP)).containsOnlyKeys(open.getId(), seen.getId());
        verify(predictions).saveAll(argThat((List<ModelPrediction> rows) -> rows.size() == 1
                && rows.get(0).getSubjectId().equals(open.getId()) && rows.get(0).getSubjectType().equals("RECEIVABLE")
                && rows.get(0).getFeatures().contains("predictedDate")));
    }

    @Test
    void theSameFactsAlwaysGiveTheSameBand() {
        // Every combination the demo data produces, over 300 different receivable ids each: noise never crosses a band.
        LocalDate[] dues = {TODAY.plusDays(10), TODAY.minusDays(5), TODAY.minusDays(45), TODAY.minusDays(120)};
        for (LocalDate due : dues) {
            for (boolean payerOverdue : new boolean[]{false, true}) {
                book.clear();
                if (payerOverdue) {
                    invoice(ACME, "Acme", ReceivableStatus.OVERDUE, TODAY.minusDays(3), "1000");
                    invoice(ACME, "Acme", ReceivableStatus.OVERDUE, TODAY.minusDays(3), "1000");
                }
                List<Receivable> subjects = IntStream.range(0, 300)
                        .mapToObj(i -> invoice(UUID.randomUUID(), "Customer " + i, ReceivableStatus.OPEN, due, "1000")).toList();
                if (payerOverdue) subjects.forEach(s -> s.setCustomerPartyId(ACME));
                Map<UUID, Prediction> all = predictor.predictOpen(CORP);
                Set<Band> bands = subjects.stream().map(s -> all.get(s.getId()).verdict().band()).collect(Collectors.toSet());
                assertThat(bands).as("due %s, payer overdue %s", due, payerOverdue).hasSize(1);
            }
        }
    }

    @Test
    void switchedOffItPredictsNothing() {
        MlProperties off = new MlProperties();
        MlProperties.Model m = new MlProperties.Model();
        m.setEnabled(false);
        off.getModels().put(PaidDatePredictor.MODEL, m);
        MarketProfileProperties market = mock(MarketProfileProperties.class);
        when(market.getDefaultTimezone()).thenReturn("Asia/Dubai");
        invoice(ACME, "Acme", ReceivableStatus.OPEN, TODAY, "1000");
        assertThat(new PaidDatePredictor(off, receivables, payments, predictions, new ObjectMapper(), market)
                .predictOpen(CORP)).isEmpty();
        verify(predictions, never()).saveAll(anyList());
    }
}
