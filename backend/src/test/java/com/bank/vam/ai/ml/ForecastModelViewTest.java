package com.bank.vam.ai.ml;

import com.bank.vam.ai.ml.ForecastModelView.ModelView;
import com.bank.vam.ai.ml.ForecastModelView.Week;
import com.bank.vam.ai.ml.PaidDatePredictor.Prediction;
import com.bank.vam.forecast.domain.ForecastCategory;
import com.bank.vam.forecast.domain.ForecastLine;
import com.bank.vam.forecast.domain.enums.ForecastDirection;
import com.bank.vam.forecast.domain.enums.ForecastSource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ForecastModelViewTest {

    static final LocalDate MON = LocalDate.of(2026, 12, 14);          // a Monday; "today" is Wednesday the 16th
    static final LocalDate TODAY = MON.plusDays(2), TO = TODAY.plusDays(27);
    static final BigDecimal OPENING = new BigDecimal("1000");

    static final ForecastCategory AR = category(ForecastDirection.IN), AP = category(ForecastDirection.OUT);

    static ForecastCategory category(ForecastDirection d) {
        ForecastCategory c = new ForecastCategory();
        c.setDirection(d);
        return c;
    }

    static ForecastLine line(ForecastCategory c, LocalDate d, String amount, String ccy, String ref) {
        return ForecastLine.builder().category(c).valueDate(d).amountMid(new BigDecimal(amount)).currency(ccy)
                .source(ref != null && ref.startsWith("receivable:") ? ForecastSource.AGING : ForecastSource.PATTERN)
                .sourceRef(ref).build();
    }

    static Prediction predicted(UUID id, String customer, LocalDate on, LocalDate earliest, LocalDate latest) {
        return new Prediction(id, "INV-" + customer, UUID.randomUUID(), customer, new BigDecimal("500"), "AED",
                on, on, earliest, latest, ModelVerdict.of(PaidDatePredictor.MODEL, "simulated-0", 0.8, List.of()));
    }

    static BigDecimal closing(ModelView v, int week, java.util.function.Function<Week, BigDecimal> f) {
        return f.apply(v.weeks().get(week));
    }

    @Test
    void onlyReceivablesMoveAndTheGapNamesThem() {
        UUID late = UUID.randomUUID(), onTime = UUID.randomUUID();
        List<ForecastLine> lines = List.of(
                line(AR, TODAY, "500", "AED", "receivable:" + late),             // week 0 -> predicted week 2
                line(AR, TODAY.plusDays(1), "200", "AED", "receivable:" + onTime),
                line(AP, TODAY.plusDays(7), "300", "AED", "payable:x"),           // week 1, stays
                line(AR, TODAY, "9999", "USD", "receivable:" + late));            // other currency: ignored
        Map<UUID, Prediction> p = Map.of(
                late, predicted(late, "Gulf Freight", MON.plusWeeks(2).plusDays(1), MON.plusWeeks(1), MON.plusWeeks(3)),
                onTime, predicted(onTime, "Acme", TODAY.plusDays(1), TODAY, TODAY.plusDays(3)));

        ModelView v = ForecastModelView.build(lines, p, "AED", OPENING, TODAY, TO);

        assertThat(v.weeks()).extracting(Week::weekStart)
                .containsExactly(MON, MON.plusWeeks(1), MON.plusWeeks(2), MON.plusWeeks(3), MON.plusWeeks(4));
        // forecast: +700 in week 0, -300 in week 1
        assertThat(v.weeks()).extracting(Week::forecastClosing).extracting(BigDecimal::intValue)
                .containsExactly(1700, 1400, 1400, 1400, 1400);
        // model: the 500 arrives in week 2
        assertThat(v.weeks()).extracting(Week::modelClosing).extracting(BigDecimal::intValue)
                .containsExactly(1200, 900, 1400, 1400, 1400);
        // low: it arrives at its latest (week 3); high: at its earliest (week 1)
        assertThat(closing(v, 2, Week::lowClosing)).isEqualByComparingTo("900");
        assertThat(closing(v, 1, Week::highClosing)).isEqualByComparingTo("1400");
        assertThat(v.moved()).isEqualTo(1);
        assertThat(v.largestGap().weekStart()).isEqualTo(MON);
        assertThat(v.largestGap().amount()).isEqualByComparingTo("-500");
        assertThat(v.largestGap().movers()).extracting(ForecastModelView.Mover::customerName).containsExactly("Gulf Freight");
        assertThat(v.weeks().get(4).modelClosing()).isEqualByComparingTo(v.weeks().get(4).forecastClosing());
    }

    @Test
    void aReceivablePredictedPastTheHorizonFallsOffTheChart() {
        UUID id = UUID.randomUUID();
        ModelView v = ForecastModelView.build(List.of(line(AR, TODAY, "500", "AED", "receivable:" + id)),
                Map.of(id, predicted(id, "Slow Co", TO.plusDays(30), TO.plusDays(20), TO.plusDays(40))), "AED", OPENING, TODAY, TO);
        assertThat(v.weeks().get(v.weeks().size() - 1).forecastClosing()).isEqualByComparingTo("1500");
        assertThat(v.weeks().get(v.weeks().size() - 1).modelClosing()).isEqualByComparingTo("1000");
    }

    @Test
    void withNoPredictionsTheTwoLinesAreTheSame() {
        ModelView v = ForecastModelView.build(List.of(line(AR, TODAY, "500", "AED", "receivable:" + UUID.randomUUID()),
                line(AR, TODAY, "100", "AED", null)), Map.of(), "AED", OPENING, TODAY, TO);
        assertThat(v.moved()).isZero();
        assertThat(v.largestGap()).isNull();
        assertThat(v.weeks()).allSatisfy(w -> assertThat(w.modelClosing()).isEqualByComparingTo(w.forecastClosing()));
    }

    @Test
    void noOpeningBalanceMeansNothingToDraw() {
        assertThat(ForecastModelView.build(List.of(), Map.of(), "AED", null, TODAY, TO).weeks()).isEmpty();
        assertThat(ForecastModelView.build(List.of(), Map.of(), null, OPENING, TODAY, TO).weeks()).isEmpty();
    }
}
