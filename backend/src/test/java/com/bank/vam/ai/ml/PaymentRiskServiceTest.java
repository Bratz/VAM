package com.bank.vam.ai.ml;

import com.bank.vam.ai.ml.ModelVerdict.Band;
import com.bank.vam.ai.ml.ModelVerdict.Reason;
import com.bank.vam.config.MarketProfileProperties;
import com.bank.vam.exception.BusinessException;
import com.bank.vam.repository.party.PartyBankAccountRepository;
import com.bank.vam.repository.party.PartyRepository;
import com.bank.vam.repository.payables.PayableRepository;
import com.bank.vam.service.audit.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PaymentRiskServiceTest {

    static final UUID CORP = UUID.randomUUID();
    /** A Wednesday, 10:00: inside business hours, so out_of_hours stays out unless a test moves the clock. */
    static final LocalDateTime WED_10AM = LocalDateTime.of(2026, 12, 16, 10, 0);

    final MlProperties ml = new MlProperties();
    final PaymentRiskQueries queries = mock(PaymentRiskQueries.class);
    final ModelPredictionRepository predictions = mock(ModelPredictionRepository.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final MarketProfileProperties market = mock(MarketProfileProperties.class);
    PaymentRiskService service;
    final List<PaymentRiskQueries.PastPayment> past = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(market.getDefaultTimezone()).thenReturn("Asia/Dubai");
        when(market.getActiveWeekend()).thenReturn(com.bank.vam.config.MarketProfile.Weekend.SAT_SUN);
        service = new PaymentRiskService(ml, queries, mock(PayableRepository.class), mock(PartyRepository.class),
                mock(PartyBankAccountRepository.class), predictions, audit, new ObjectMapper(), market);
        at(WED_10AM);
        when(queries.paymentsTo(eq(CORP), anyString())).thenReturn(past);
        when(queries.knownCountries(eq(CORP), anyString())).thenReturn(List.of("AE", "GB"));
    }

    void at(LocalDateTime t) {
        service.clock = Clock.fixed(t.atZone(ZoneId.of("Asia/Dubai")).toInstant(), ZoneId.of("Asia/Dubai"));
    }

    void paid(String account, String amount, LocalDateTime when) {
        PaymentRiskQueries.PastPayment p = mock(PaymentRiskQueries.PastPayment.class);
        when(p.getAccount()).thenReturn(account);
        when(p.getAmount()).thenReturn(new BigDecimal(amount));
        when(p.getCurrency()).thenReturn("AED");
        when(p.getAt()).thenReturn(when);
        past.add(p);
    }

    static PaymentRiskService.Intent pay(String account, String amount, String country) {
        return new PaymentRiskService.Intent(CORP, " Gulf  Steel LLC", account, country, new BigDecimal(amount), "AED",
                null, null);
    }

    static List<String> factors(ModelVerdict v) {
        return v.reasons().stream().map(Reason::factor).toList();
    }

    @Test
    void aRegularPaymentToAKnownSupplierIsLow() {
        for (int i = 0; i < 5; i++) paid("AE07 0331 2345", "4200.50", WED_10AM.minusDays(30L * (i + 1)));
        ModelVerdict v = service.score(pay("AE0703312345", "4310.25", "AE"));
        assertThat(v.reasons()).isEmpty();
        assertThat(v.band()).isEqualTo(Band.LOW);
        assertThat(v.score()).isBetween(0.0, 0.1);
        assertThat(v.version()).isEqualTo(MlProperties.SIMULATED_VERSION);
    }

    @Test
    void aKnownSupplierOnANewAccountForTenTimesTheUsualIsHigh() {
        for (int i = 0; i < 5; i++) paid("AE0703312345", "4000", WED_10AM.minusDays(30L * (i + 1)));
        ModelVerdict v = service.score(pay("GB29NWBK60161331926819", "40000", "AE"));
        assertThat(factors(v)).containsExactly("new_account", "amount_spike", "round_amount");
        assertThat(v.reasons().get(0).detail()).isEqualTo("Paid 5 times before, never to this account");
        assertThat(v.reasons().get(1).detail()).isEqualTo("10× the usual AED 4000.00");
        assertThat(v.band()).isEqualTo(Band.HIGH);
    }

    @Test
    void aFirstPaymentAbroadOutOfHoursIsMediumAndEachFactorIsTrue() {
        at(LocalDateTime.of(2026, 12, 19, 22, 30));   // a Saturday night in Dubai
        ModelVerdict v = service.score(pay("DE89370400440532013000", "7350.20", "DE"));
        assertThat(factors(v)).containsExactly("first_payment", "unusual_country", "out_of_hours");
        assertThat(v.reasons().get(1).detail()).isEqualTo("No entity or counterparty of this corporate is in DE");
        assertThat(v.band()).isEqualTo(Band.MEDIUM);
    }

    @Test
    void repeatedPaymentsTheSameDayCount() {
        paid("AE0703312345", "1000", WED_10AM.minusHours(1));
        paid("AE0703312345", "1000", WED_10AM.minusHours(3));
        paid("AE0703312345", "1000", WED_10AM.minusDays(40));
        assertThat(factors(service.score(pay("AE0703312345", "1000", "AE")))).containsExactly("velocity");
    }

    @Test
    void theSamePaymentAlwaysScoresTheSame() {
        double a = service.score(pay("AE1", "5000", "AE")).score();
        double b = service.score(pay("AE1", "5000", "AE")).score();
        double c = service.score(pay("AE1", "5001", "AE")).score();
        assertThat(a).isEqualTo(b).isNotEqualTo(c);
    }

    @Test
    void noiseMovesTheNumberButNeverTheBand() {
        // First payment + round amount sums to 0.30 and a new account alone to 0.40, the MEDIUM cut-off itself.
        for (int i = 0; i < 300; i++) {
            assertThat(service.score(pay("AE" + i, "20000", "AE")).band()).isEqualTo(Band.LOW);
        }
        paid("AE0703312345", "4000", WED_10AM.minusDays(60));
        for (int i = 0; i < 300; i++) {
            assertThat(service.score(pay("GB" + i, "4000.25", "AE")).band()).isEqualTo(Band.MEDIUM);
        }
    }

    @Test
    void highNeedsANoteAndTheNoteIsAudited() {
        for (int i = 0; i < 5; i++) paid("AE0703312345", "4000", WED_10AM.minusDays(30L * (i + 1)));
        PaymentRiskService.Intent risky = pay("GB29NWBK60161331926819", "40000", "AE");

        assertThatThrownBy(() -> service.checkBeforePayment(risky, "  "))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Payment needs a note").hasMessageContaining("never to this account");
        verifyNoInteractions(predictions, audit);

        service.checkBeforePayment(risky, "Supplier changed banks; confirmed by phone with their CFO");
        verify(predictions).save(argThat(p -> p.getBand() == Band.HIGH && "RELEASED_WITH_NOTE".equals(p.getOutcome())
                && "PAYMENT".equals(p.getSubjectType()) && p.getReasons().contains("new_account")));
        verify(audit).record(eq("PAYMENT_RISK_NOTE"), eq("PAYMENT"), any(), eq(CORP),
                contains("confirmed by phone"), argThat(m -> m.get("note") != null));
    }

    @Test
    void lowAndMediumPassWithoutANoteAndAreRecorded() {
        service.checkBeforePayment(pay("AE1", "5000.10", "AE"), null);
        verify(predictions).save(argThat(p -> "RELEASED".equals(p.getOutcome())));
        verifyNoInteractions(audit);
    }

    @Test
    void switchedOffItScoresNothingAndBlocksNothing() {
        MlProperties.Model off = new MlProperties.Model();
        off.setEnabled(false);
        ml.getModels().put(PaymentRiskService.MODEL, off);
        assertThat(service.checkBeforePayment(pay("X", "99000", "ZZ"), null)).isNull();
        verifyNoInteractions(queries, predictions);
    }
}
