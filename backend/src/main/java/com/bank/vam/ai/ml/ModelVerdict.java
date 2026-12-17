package com.bank.vam.ai.ml;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;

/**
 * What one model said about one subject: a score in [0, 1], its band, and the factors behind it — the same shape
 * uc05's route quote returns ({@code estimate} with its {@code top} factors), so a screen can show any model's answer
 * the same way.
 *
 * <p>A model only ever adds caution: a band can flag, warn or ask for a note, never clear or approve. A LOW band means
 * "nothing to add", not "safe".
 *
 * <p>{@code version} is {@link MlProperties#SIMULATED_VERSION} while a model runs on its simulated logic; the screens
 * label such a verdict "Simulated" (the convention from the 2026-11-10 no-fake-data decision).
 *
 * @param reasons true facts about the subject, largest contribution first — even a simulated score shows only real
 *                reasons; the noise is in the number, never in the explanation
 */
public record ModelVerdict(String model, String version, double score, Band band, List<Reason> reasons, Instant at) {

    public enum Band {
        LOW, MEDIUM, HIGH;

        // ponytail: one set of cut-offs for every model; give a model its own when one needs different ones.
        public static Band of(double score) {
            return score >= 0.7 ? HIGH : score >= 0.4 ? MEDIUM : LOW;
        }
    }

    /** One factor: what it is ({@code "new_beneficiary"}), what it means to a person, and how much it added. */
    public record Reason(String factor, String detail, double weight) {}

    public static ModelVerdict of(String model, String version, double score, List<Reason> reasons) {
        double s = Math.max(0, Math.min(1, score));
        return new ModelVerdict(model, version, s, Band.of(s), List.copyOf(reasons), Instant.now());
    }

    /**
     * A stable number in [0, 1) for {@code key} — the "random" part of a simulated model. Hashing the subject's id
     * instead of calling a random generator means the same payment scores the same on every view, in every test, and
     * in the demo as in its rehearsal.
     */
    public static double simulatedNoise(String key) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            long bits = 0;
            for (int i = 0; i < 7; i++) bits = (bits << 8) | (h[i] & 0xff);   // 56 bits, always non-negative
            return bits / (double) (1L << 56);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every JVM", e);
        }
    }
}
