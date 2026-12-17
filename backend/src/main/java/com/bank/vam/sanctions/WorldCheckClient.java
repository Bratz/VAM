package com.bank.vam.sanctions;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * LSEG World-Check One API v3: OAuth 2.0, create-and-screen a case, re-screen it, read its results.
 *
 * <p><b>What is verified, and what is not.</b> LSEG's field-level schema is behind a sign-in (2026-12-17: the
 * schema reference, security page and Postman samples all answer 401). The user chose to build to the best-known
 * shapes and keep every unverified name in this one class and in the stub's mappings
 * ({@code resources/worldcheck-stub/mappings}). Before going live, check each item marked UNVERIFIED against the
 * v3 schema reference.
 * <ul>
 *   <li>Verified (public quick start): host {@code api.risk.lseg.com}; prefix {@code /screening/v3}; token at
 *       {@code POST /auth/oauth2/v1/token} with Basic auth of the service account, then {@code Bearer}; create and
 *       screen with {@code POST /cases?screen=SYNC}, matches under {@code results}; actions take
 *       {@code caseSystemId}; {@code application/json} (415 otherwise).</li>
 *   <li>UNVERIFIED: the token request's grant type and the response names ({@code access_token}, {@code expires_in},
 *       standard OAuth); the case body ({@code groupId}, {@code entityType}, {@code caseId}, {@code name},
 *       {@code providerTypes}); the result fields; the re-screen path ({@code /cases/{id}/screeningRequest}, the v2
 *       name); {@code GET /cases/{id}/results}; the resolution toolkit path and shape.</li>
 * </ul>
 *
 * <p>One class, no interface, like {@code PaymentRoutingClient}: the stub stands in at the HTTP level, so this
 * same code runs against it and against LSEG.
 */
@Slf4j
@Component
public class WorldCheckClient {

    static final String SCREENING = "/screening/v3";
    private static final String WATCHLIST = "WATCHLIST";

    private final RestTemplate http;
    private final WorldCheckProperties props;
    private final ObjectProvider<WorldCheckStub> stub;

    private volatile String token;
    private volatile Instant tokenExpires = Instant.EPOCH;
    private volatile Map<String, String> statusTypes;

    public WorldCheckClient(RestTemplateBuilder builder, WorldCheckProperties props, ObjectProvider<WorldCheckStub> stub) {
        this.props = props;
        this.stub = stub;
        // Its own timeout: a slow World-Check must fail a payment quickly (fail closed), not hold it.
        this.http = builder
                .setConnectTimeout(Duration.ofMillis(props.getTimeoutMs()))
                .setReadTimeout(Duration.ofMillis(props.getTimeoutMs()))
                .build();
    }

    // ------------------------------------------------------------------ the shapes (UNVERIFIED, see class doc)

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Resolution(String statusId, String riskId, String reasonId, String resolutionRemark) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Result(String resultId, String referenceId, String matchStrength, String matchedTerm,
                         String submittedTerm, List<String> categories, Resolution resolution) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Case(String caseId, String caseSystemId, List<Result> results) {
        public List<Result> results() {
            return results == null ? List.of() : results;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Token(@JsonProperty("access_token") String accessToken, @JsonProperty("expires_in") Long expiresIn) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Status(String id, String label, String type) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ResolutionFields(List<Status> statuses) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Toolkit(ResolutionFields resolutionFields) {}

    // ------------------------------------------------------------------ the calls

    /** Creates a case for {@code name} and screens it now. {@code caseId} is ours (World-Check's is caseSystemId). */
    public Case createAndScreen(String caseId, String name, String entityType) {
        Map<String, Object> body = Map.of(
                "groupId", props.getGroupId(),
                "entityType", entityType,
                "caseId", caseId,
                "name", name,
                "providerTypes", List.of(WATCHLIST));
        return http.exchange(url(SCREENING + "/cases?screen=SYNC"), HttpMethod.POST, json(body), Case.class).getBody();
    }

    /** Screens an existing case again and returns its current results, resolutions made in World-Check included. */
    public Case rescreen(String caseSystemId) {
        http.exchange(url(SCREENING + "/cases/" + caseSystemId + "/screeningRequest"), HttpMethod.POST,
                json(Map.of()), Void.class);
        Result[] results = http.exchange(url(SCREENING + "/cases/" + caseSystemId + "/results"), HttpMethod.GET,
                json(null), Result[].class).getBody();
        return new Case(null, caseSystemId, results == null ? List.of() : List.of(results));
    }

    /**
     * What a resolution's {@code statusId} means: POSITIVE, POSSIBLE, FALSE or UNSPECIFIED. Status ids are per
     * group and opaque, so the group's resolution toolkit maps them; read once and kept.
     */
    public String statusType(String statusId) {
        if (statusId == null) return null;
        Map<String, String> types = statusTypes;
        if (types == null) {
            Toolkit kit = http.exchange(url(SCREENING + "/groups/" + props.getGroupId() + "/resolutionToolkits/" + WATCHLIST),
                    HttpMethod.GET, json(null), Toolkit.class).getBody();
            types = new HashMap<>();
            if (kit != null && kit.resolutionFields() != null && kit.resolutionFields().statuses() != null) {
                for (Status s : kit.resolutionFields().statuses()) types.put(s.id(), s.type());
            }
            statusTypes = types;
        }
        return types.get(statusId);
    }

    // ------------------------------------------------------------------ plumbing

    private String base() {
        WorldCheckStub s = props.isStub() ? stub.getIfAvailable() : null;
        return s != null ? s.baseUrl() : props.getBaseUrl();
    }

    private String url(String path) {
        return base() + path;
    }

    private HttpEntity<Object> json(Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setAccept(List.of(MediaType.APPLICATION_JSON));
        h.setBearerAuth(token());
        return new HttpEntity<>(body, h);
    }

    private synchronized String token() {
        if (token != null && Instant.now().isBefore(tokenExpires)) return token;
        HttpHeaders h = new HttpHeaders();
        h.setBasicAuth(props.getClientId(), props.getClientSecret());
        h.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        LinkedMultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        Token t = http.exchange(url("/auth/oauth2/v1/token"), HttpMethod.POST, new HttpEntity<>(form, h), Token.class)
                .getBody();
        if (t == null || t.accessToken() == null) throw new IllegalStateException("World-Check returned no access token");
        token = t.accessToken();
        // A minute early, so a token never expires between this check and LSEG reading it.
        tokenExpires = Instant.now().plusSeconds(Math.max(60, t.expiresIn() == null ? 300 : t.expiresIn()) - 60);
        return token;
    }
}
