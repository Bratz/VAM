package com.bank.vam.sanctions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * A stub of the World-Check One API, run in-process on a free localhost port (decision D5): {@link WorldCheckClient}
 * talks HTTP to it exactly as it would to LSEG, so going live changes the URL and keys only.
 *
 * <p>In-process rather than a WireMock container because local development runs without Docker; the mappings in
 * {@code resources/worldcheck-stub/mappings} are plain WireMock JSON, so a standalone WireMock can serve them unchanged.
 *
 * <p>Outcomes are chosen by the screened name, case-insensitively:
 * <ul>
 *   <li>contains {@code SANCTIONED}: a STRONG match, unresolved, so payments are blocked</li>
 *   <li>contains {@code PEP}: a MEDIUM match, unresolved, so payments are blocked</li>
 *   <li>contains {@code CLEARED}: a match already resolved FALSE in World-Check, so payments go through</li>
 *   <li>contains {@code WCDOWN}: the service answers 503, so payments are blocked as "screening unavailable"</li>
 *   <li>anything else: no match</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "vam.sanctions.world-check", name = "stub", havingValue = "true")
public class WorldCheckStub {

    private final WireMockServer server;

    public WorldCheckStub() throws IOException {
        server = new WireMockServer(options().dynamicPort().bindAddress("127.0.0.1"));
        // Mappings are read through Spring, not WireMock's usingFilesUnderClasspath: WireMock opens the jar as a file
        // and cannot parse Spring Boot 3.2's nested: URLs, so the packaged app failed to start (it ran fine from mvn).
        Resource[] mappings = new PathMatchingResourcePatternResolver()
                .getResources("classpath:worldcheck-stub/mappings/*.json");
        for (Resource r : mappings) {
            server.addStubMapping(StubMapping.buildFrom(r.getContentAsString(StandardCharsets.UTF_8)));
        }
        server.start();
        log.info("World-Check One stub listening on {} with {} mappings (vam.sanctions.world-check.stub=true)",
                baseUrl(), mappings.length);
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.port();
    }

    @PreDestroy
    void stop() {
        server.stop();
    }
}
