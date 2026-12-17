package com.bank.vam.sanctions;

import com.bank.vam.exception.BusinessException;
import com.bank.vam.sanctions.SanctionsScreening.Outcome;
import com.bank.vam.sanctions.WorldCheckClient.Resolution;
import com.bank.vam.sanctions.WorldCheckClient.Result;
import com.bank.vam.service.audit.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class SanctionsScreeningServiceTest {

    final WorldCheckProperties props = new WorldCheckProperties();
    final WorldCheckClient client = mock(WorldCheckClient.class);
    final SanctionsScreeningRepository repo = mock(SanctionsScreeningRepository.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
    SanctionsScreeningService service;

    @BeforeEach
    void setUp() {
        props.setStub(true);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(repo.findBySubjectKey(anyString())).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(client.statusType("st-false")).thenReturn("FALSE");
        when(client.statusType("st-positive")).thenReturn("POSITIVE");
        when(client.statusType("st-possible")).thenReturn("POSSIBLE");
        service = new SanctionsScreeningService(props, client, repo, audit, new ObjectMapper(), tm);
    }

    static Result match(String statusId) {
        return new Result("r1", "e1", "STRONG", "X", "X", List.of("Sanctions"),
                statusId == null ? null : new Resolution(statusId, null, null, null));
    }

    void worldCheckAnswers(Result... results) {
        when(client.createAndScreen(anyString(), anyString(), anyString()))
                .thenReturn(new WorldCheckClient.Case(null, "case-1", List.of(results)));
    }

    @Test
    void outcomesFollowTheResolutionsInWorldCheck() {
        assertThat(service.classify(List.of())).isEqualTo(Outcome.CLEAR);
        assertThat(service.classify(List.of(match(null)))).isEqualTo(Outcome.POTENTIAL_MATCH);
        assertThat(service.classify(List.of(match("st-possible")))).isEqualTo(Outcome.POTENTIAL_MATCH);
        assertThat(service.classify(List.of(match("st-false"), match("st-false")))).isEqualTo(Outcome.FALSE_POSITIVE);
        assertThat(service.classify(List.of(match("st-false"), match(null)))).isEqualTo(Outcome.POTENTIAL_MATCH);
        assertThat(service.classify(List.of(match("st-false"), match("st-positive")))).isEqualTo(Outcome.CONFIRMED_MATCH);
    }

    @Test
    void aPossibleMatchBlocksThePaymentAndIsRecordedWithItsAuditEntry() {
        worldCheckAnswers(match(null));
        assertThatThrownBy(() -> service.checkBeforePayment("Northwind Holdings"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("sanctions review").hasMessageContaining("case-1")
                .hasMessageContaining("Resolve it in World-Check");
        verify(repo).save(argThat(s -> s.getOutcome() == Outcome.POTENTIAL_MATCH
                && s.getSubjectKey().equals("NORTHWIND HOLDINGS") && "case-1".equals(s.getCaseSystemId())));
        verify(audit).record(eq("SANCTIONS_SCREENED"), eq("SANCTIONS_SCREENING"), any(), anyString(), any());
    }

    @Test
    void aConfirmedMatchBlocksAndAFalsePositivePasses() {
        worldCheckAnswers(match("st-positive"));
        assertThatThrownBy(() -> service.checkBeforePayment("A")).hasMessageContaining("confirmed sanctions match");

        worldCheckAnswers(match("st-false"));
        service.checkBeforePayment("B");
    }

    @Test
    void anUnreachableWorldCheckBlocksThePayment() {
        when(client.createAndScreen(anyString(), anyString(), anyString())).thenThrow(new RuntimeException("503"));
        assertThatThrownBy(() -> service.checkBeforePayment("Acme"))
                .hasMessageContaining("screening is unavailable");
        verify(repo).save(argThat(s -> s.getOutcome() == Outcome.UNAVAILABLE && "503".equals(s.getError())));
    }

    @Test
    void aBeneficiaryWithoutANameIsBlockedOnlyWhenScreeningIsOn() {
        assertThatThrownBy(() -> service.checkBeforePayment("  ")).hasMessageContaining("has no name");

        props.setStub(false);
        service.checkBeforePayment(null);
        service.checkBeforePayment("Northwind");
        verifyNoInteractions(client);
    }

    @Test
    void aRecentClearIsReusedButAStaleOneAndAnyMatchAreScreenedAgainOnTheirCase() {
        SanctionsScreening recent = row(Outcome.CLEAR, LocalDateTime.now().minusHours(2));
        when(repo.findBySubjectKey("ACME")).thenReturn(Optional.of(recent));
        service.checkBeforePayment("acme");
        verifyNoInteractions(client);

        SanctionsScreening stale = row(Outcome.CLEAR, LocalDateTime.now().minusHours(25));
        when(repo.findBySubjectKey("ACME")).thenReturn(Optional.of(stale));
        when(client.rescreen("case-9")).thenReturn(new WorldCheckClient.Case(null, "case-9", List.of()));
        service.checkBeforePayment("Acme");
        verify(client).rescreen("case-9");

        // A match resolved FALSE since the last payment: the re-screen of the same case reads it, and the payment runs.
        SanctionsScreening blocked = row(Outcome.POTENTIAL_MATCH, LocalDateTime.now().minusMinutes(5));
        when(repo.findBySubjectKey("ACME")).thenReturn(Optional.of(blocked));
        when(client.rescreen("case-9")).thenReturn(new WorldCheckClient.Case(null, "case-9", List.of(match("st-false"))));
        service.checkBeforePayment("Acme");
        verify(client, never()).createAndScreen(anyString(), anyString(), anyString());
    }

    @Test
    void theSameNameAlwaysGetsTheSameCaseId() {
        assertThat(SanctionsScreeningService.caseIdFor(SanctionsScreening.keyOf(" acme  trading ")))
                .isEqualTo(SanctionsScreeningService.caseIdFor(SanctionsScreening.keyOf("ACME TRADING")));
    }

    static SanctionsScreening row(Outcome outcome, LocalDateTime checkedAt) {
        SanctionsScreening s = new SanctionsScreening();
        s.setSubjectKey("ACME");
        s.setName("Acme");
        s.setCaseSystemId("case-9");
        s.setOutcome(outcome);
        s.setCheckedAt(checkedAt);
        return s;
    }
}
