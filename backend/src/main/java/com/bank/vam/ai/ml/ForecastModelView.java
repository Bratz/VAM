package com.bank.vam.ai.ml;

import com.bank.vam.ai.ml.PaidDatePredictor.Prediction;
import com.bank.vam.forecast.domain.ForecastLine;
import com.bank.vam.forecast.domain.enums.ForecastDirection;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The forecast's "Model view" (proposal #4): the same run, with each open receivable arriving when Invoice AI predicts
 * instead of when the forecast puts it. Computed on read and never stored, so nothing that sums a forecast run (its
 * totals, the variance back-test, the Copilot and MCP tools) can count it twice. Only receivables move; every other
 * line stays where the forecast put it, so every gap between the two lines has a named cause.
 */
public final class ForecastModelView {

    private ForecastModelView() {
    }

    /** One week: closing balances of the forecast, the Model view, and the Model view's range (receivables late / early). */
    public record Week(LocalDate weekStart, BigDecimal forecastClosing, BigDecimal modelClosing,
                       BigDecimal lowClosing, BigDecimal highClosing) {}

    /** A receivable the Model view moves: from the forecast's date to the predicted one. */
    public record Mover(String customerName, String receivableNumber, BigDecimal amount, LocalDate forecastDate,
                        LocalDate predictedDate) {}

    /** The week where the two lines are furthest apart ({@code amount} = model − forecast) and who moves it most. */
    public record Gap(LocalDate weekStart, BigDecimal amount, List<Mover> movers) {}

    public record ModelView(String currency, List<Week> weeks, Gap largestGap, int moved) {}

    private static final int FORECAST = 0, MODEL = 1, LOW = 2, HIGH = 3;

    /**
     * @param lines   the run's lines in {@code [from, to]}
     * @param opening today's cash in {@code currency}, as the forecast summary uses; null means no balance to run
     */
    public static ModelView build(List<ForecastLine> lines, Map<UUID, Prediction> predictions, String currency,
                                  BigDecimal opening, LocalDate from, LocalDate to) {
        if (currency == null || opening == null) return new ModelView(currency, List.of(), null, 0);
        TreeMap<LocalDate, BigDecimal[]> net = new TreeMap<>();
        for (LocalDate w = monday(from); !w.isAfter(monday(to)); w = w.plusWeeks(1)) {
            net.put(w, new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
        }
        List<Mover> movers = new ArrayList<>();
        for (ForecastLine l : lines) {
            if (!currency.equalsIgnoreCase(l.getCurrency()) || l.getAmountMid() == null) continue;
            BigDecimal signed = l.getCategory().getDirection() == ForecastDirection.IN ? l.getAmountMid() : l.getAmountMid().negate();
            UUID id = receivableId(l.getSourceRef());
            Prediction p = id == null ? null : predictions.get(id);
            LocalDate d = l.getValueDate();
            add(net, d, FORECAST, signed);
            add(net, p == null ? d : p.predictedDate(), MODEL, signed);
            add(net, p == null ? d : p.latest(), LOW, signed);      // money late = the low balance
            add(net, p == null ? d : p.earliest(), HIGH, signed);
            if (p != null && !p.predictedDate().equals(d)) {
                movers.add(new Mover(p.customerName(), p.receivableNumber(), l.getAmountMid(), d, p.predictedDate()));
            }
        }
        BigDecimal[] running = {opening, opening, opening, opening};
        List<Week> weeks = new ArrayList<>(net.size());
        Week widest = null;
        for (var e : net.entrySet()) {
            for (int i = 0; i < 4; i++) running[i] = running[i].add(e.getValue()[i]);
            Week w = new Week(e.getKey(), running[FORECAST], running[MODEL], running[LOW], running[HIGH]);
            weeks.add(w);
            if (gap(w).signum() != 0 && (widest == null || gap(w).abs().compareTo(gap(widest).abs()) > 0)) widest = w;
        }
        return new ModelView(currency, weeks, widest == null ? null : gapAt(widest, movers), movers.size());
    }

    /** The receivables that put the gap at week {@code w}: moved across its end, largest first. */
    private static Gap gapAt(Week w, List<Mover> movers) {
        LocalDate end = w.weekStart().plusDays(6);
        List<Mover> across = movers.stream()
                .filter(m -> !m.forecastDate().isAfter(end) != !m.predictedDate().isAfter(end))
                .sorted(Comparator.comparing(Mover::amount).reversed())
                .limit(3).toList();
        return new Gap(w.weekStart(), gap(w), across);
    }

    private static BigDecimal gap(Week w) {
        return w.modelClosing().subtract(w.forecastClosing());
    }

    /** Adds to the week of {@code d}; a date past the horizon falls off the chart, as the forecast drops such lines. */
    private static void add(TreeMap<LocalDate, BigDecimal[]> net, LocalDate d, int column, BigDecimal amount) {
        BigDecimal[] week = net.get(monday(d));
        if (week != null) week[column] = week[column].add(amount);
    }

    private static LocalDate monday(LocalDate d) {
        return d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    static UUID receivableId(String sourceRef) {
        if (sourceRef == null || !sourceRef.startsWith("receivable:")) return null;
        try {
            return UUID.fromString(sourceRef.substring("receivable:".length()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
