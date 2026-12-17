package com.bank.vam.sanctions;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * {@code vam.sanctions.world-check.*}: LSEG World-Check One (decisions D1-D5 in
 * tasks/ml-placeholder-models-proposal.md).
 *
 * <p>Screening is on when either {@code stub} is true (an in-process stub of the API answers, see
 * {@link WorldCheckStub}) or {@code base-url} is set (the real service). With neither, parties show "not screened"
 * and payments run as they always have. Going live is: {@code stub: false}, {@code base-url}, the service-account
 * credentials and the group id.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "vam.sanctions.world-check")
public class WorldCheckProperties {

    /** Answer from the in-process stub instead of LSEG. Wins over {@link #baseUrl}. */
    private boolean stub = false;

    /** Gateway host, e.g. {@code https://api.risk.lseg.com} (the screening and OAuth paths are appended). */
    private String baseUrl = "";

    /** OAuth 2.0 service account: the uuid and password LSEG issues (sent as Basic auth to the token endpoint). */
    private String clientId = "";
    private String clientSecret = "";

    /** The World-Check group cases are created in ({@code GET /groups}). */
    private String groupId = "";

    private int timeoutMs = 5000;

    /** How long a clear result is reused before a payment screens the beneficiary again (decision D2). */
    private int clearValidHours = 24;

    public boolean configured() {
        return stub || (baseUrl != null && !baseUrl.isBlank());
    }
}
