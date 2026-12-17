package com.bank.vam.sanctions;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.HttpServerErrorException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The real client against the in-process stub, over HTTP: the mappings answer what WorldCheckStub's doc promises. */
class WorldCheckStubTest {

    static WorldCheckStub stub;
    static WorldCheckClient client;

    @BeforeAll
    static void start() throws Exception {
        stub = new WorldCheckStub();
        WorldCheckProperties props = new WorldCheckProperties();
        props.setStub(true);
        props.setGroupId("stub-group");
        client = new WorldCheckClient(new RestTemplateBuilder(), props,
                new StaticListableBeanFactory(Map.of("stub", stub)).getBeanProvider(WorldCheckStub.class));
    }

    @AfterAll
    static void stop() {
        stub.stop();
    }

    @Test
    void anOrdinaryNameHasNoMatch() {
        WorldCheckClient.Case c = client.createAndScreen("APT-1", "Acme Trading LLC", "ORGANISATION");
        assertThat(c.caseSystemId()).isEqualTo("stub-case-clear");
        assertThat(c.results()).isEmpty();
    }

    @Test
    void sanctionedAndPepNamesMatchUnresolvedWhateverTheirCase() {
        WorldCheckClient.Case s = client.createAndScreen("APT-2", "Northwind Sanctioned Holdings", "ORGANISATION");
        assertThat(s.results()).singleElement().satisfies(r -> {
            assertThat(r.matchStrength()).isEqualTo("STRONG");
            assertThat(r.resolution()).isNull();
        });

        WorldCheckClient.Case p = client.createAndScreen("APT-3", "Minister pep", "INDIVIDUAL");
        assertThat(p.results()).singleElement().extracting(WorldCheckClient.Result::matchStrength).isEqualTo("MEDIUM");
    }

    @Test
    void aClearedNameMatchesButIsResolvedFalseInWorldCheck() {
        WorldCheckClient.Case c = client.createAndScreen("APT-4", "Cleared Exports Ltd", "ORGANISATION");
        WorldCheckClient.Result r = c.results().get(0);
        assertThat(client.statusType(r.resolution().statusId())).isEqualTo("FALSE");
        assertThat(client.statusType("st-positive")).isEqualTo("POSITIVE");
    }

    @Test
    void reScreeningReadsTheCaseResultsBack() {
        assertThat(client.rescreen("stub-case-sanctioned").results()).hasSize(1);
        assertThat(client.rescreen("stub-case-clear").results()).isEmpty();
    }

    @Test
    void wcdownMakesTheServiceFail() {
        assertThatThrownBy(() -> client.createAndScreen("APT-5", "WCDOWN test", "ORGANISATION"))
                .isInstanceOf(HttpServerErrorException.class);
    }
}
