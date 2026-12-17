package com.bank.vam.ai.ml;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

/**
 * {@code vam.ml.models.<name>.*}. A model with no entry is on and simulated — on by default is the 2026-12-17
 * decision (D8). Setting {@code base-url} points a model at a real model service, the same switch uc05 routing uses
 * ({@code vam.routing.base-url}): empty means the simulated logic runs.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "vam.ml")
public class MlProperties {

    /** The version a simulated model reports; recorded in model_prediction, not shown (decision D10). */
    public static final String SIMULATED_VERSION = "simulated-0";

    private Map<String, Model> models = new HashMap<>();

    @Getter
    @Setter
    public static class Model {
        private boolean enabled = true;
        private String baseUrl = "";
    }

    public Model model(String name) {
        return models.getOrDefault(name, new Model());
    }

    public boolean enabled(String name) {
        return model(name).isEnabled();
    }

    public boolean simulated(String name) {
        String url = model(name).getBaseUrl();
        return url == null || url.isBlank();
    }
}
