package com.bank.vam.ai.ml;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ModelVerdictTest {

    @Test
    void simulatedNoiseIsStableForAKeyAndSpreadAcrossKeys() {
        assertThat(ModelVerdict.simulatedNoise("payable:42")).isEqualTo(ModelVerdict.simulatedNoise("payable:42"));

        double[] values = IntStream.range(0, 2000).mapToDouble(i -> ModelVerdict.simulatedNoise("k" + i)).toArray();
        assertThat(java.util.Arrays.stream(values).allMatch(v -> v >= 0 && v < 1)).isTrue();
        // Similar keys must not bunch up: each tenth of [0, 1) gets a fair share (expected 200 each).
        for (int d = 0; d < 10; d++) {
            double lo = d / 10.0, hi = (d + 1) / 10.0;
            long n = java.util.Arrays.stream(values).filter(v -> v >= lo && v < hi).count();
            assertThat(n).as("values in [%s, %s)", lo, hi).isBetween(140L, 260L);
        }
    }

    @Test
    void bandsCutAtPointFourAndPointSevenAndScoresAreClamped() {
        assertThat(ModelVerdict.Band.of(0.39)).isEqualTo(ModelVerdict.Band.LOW);
        assertThat(ModelVerdict.Band.of(0.4)).isEqualTo(ModelVerdict.Band.MEDIUM);
        assertThat(ModelVerdict.Band.of(0.69)).isEqualTo(ModelVerdict.Band.MEDIUM);
        assertThat(ModelVerdict.Band.of(0.7)).isEqualTo(ModelVerdict.Band.HIGH);

        ModelVerdict v = ModelVerdict.of("payment-risk", MlProperties.SIMULATED_VERSION, 1.4, List.of());
        assertThat(v.score()).isEqualTo(1.0);
        assertThat(v.band()).isEqualTo(ModelVerdict.Band.HIGH);
    }

    @Test
    void aModelWithNoSettingsIsOnAndSimulatedUntilGivenAUrl() {
        MlProperties props = new MlProperties();
        assertThat(props.enabled("payment-risk")).isTrue();
        assertThat(props.simulated("payment-risk")).isTrue();

        MlProperties.Model real = new MlProperties.Model();
        real.setBaseUrl("http://risk-model:8070");
        props.getModels().put("payment-risk", real);
        assertThat(props.simulated("payment-risk")).isFalse();
    }
}
