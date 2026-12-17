package com.bank.vam.service;

import com.bank.vam.ai.ml.PaymentRiskService;
import com.bank.vam.dto.TransactionDto;
import com.bank.vam.entity.VirtualAccount;
import com.bank.vam.exception.BusinessException;
import com.bank.vam.repository.VirtualAccountRepository;
import com.bank.vam.sanctions.SanctionsScreeningService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Every way a payment executes (Transfers, POBO, the in-house 6-leg posting; Payables and ISO 20022 call these three)
 * runs the sanctions check before it reads anything, and hands the AI risk check the payment and its note.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PaymentChecksTest {

    @Mock VirtualAccountRepository vas;
    @Mock SanctionsScreeningService sanctions;
    @Mock PaymentRiskService risk;
    @InjectMocks TransactionService service;

    static final UUID CORP = UUID.randomUUID();

    final TransactionDto.PaymentRequest payment = TransactionDto.PaymentRequest.builder()
            .fromVaId(UUID.randomUUID()).amount(new BigDecimal("40000")).currency("AED")
            .beneficiaryName("Northwind SANCTIONED").beneficiaryAccount("GB29NWBK60161331926819")
            .riskNote("confirmed by phone").build();
    final TransactionDto.PoboPaymentRequest pobo = TransactionDto.PoboPaymentRequest.builder()
            .ownerVaId(UUID.randomUUID()).payerVaId(UUID.randomUUID()).amount(new BigDecimal("40000"))
            .beneficiaryName("Northwind SANCTIONED").beneficiaryAccount("GB29NWBK60161331926819")
            .riskNote("confirmed by phone").build();

    private void eachPath(Consumer<Runnable> check) {
        check.accept(() -> service.makePayment(payment));
        check.accept(() -> service.makePoboPayment(pobo));
        check.accept(() -> service.makeIhb6LegPoboPayment(pobo));
    }

    @Test
    void aSanctionsMatchStopsEveryPathBeforeAnythingIsRead() {
        doThrow(new BusinessException("Payment blocked: sanctions review"))
                .when(sanctions).checkBeforePayment("Northwind SANCTIONED");
        eachPath(pay -> assertThatThrownBy(pay::run).hasMessageContaining("sanctions review"));
        verify(sanctions, times(3)).checkBeforePayment("Northwind SANCTIONED");
        verifyNoInteractions(vas, risk);
    }

    @Test
    void everyPathAsksTheRiskCheckWithThePaymentAndItsNote() {
        VirtualAccount va = new VirtualAccount();
        va.setCorporateId(CORP);
        va.setCurrencyCode("AED");
        when(vas.findById(any())).thenReturn(Optional.of(va));
        PaymentRiskService.Intent intent = new PaymentRiskService.Intent(CORP, "Northwind SANCTIONED",
                "GB29NWBK60161331926819", null, new BigDecimal("40000"), "AED", null, null);
        when(risk.intent(eq(CORP), eq("Northwind SANCTIONED"), eq("GB29NWBK60161331926819"), isNull(),
                eq(new BigDecimal("40000")), eq("AED"), isNull())).thenReturn(intent);
        // Stop each path at the risk check, as a HIGH payment without a note would be stopped.
        when(risk.checkBeforePayment(intent, "confirmed by phone")).thenThrow(new BusinessException("Payment needs a note"));

        eachPath(pay -> assertThatThrownBy(pay::run).hasMessageContaining("Payment needs a note"));
        verify(risk, times(3)).checkBeforePayment(intent, "confirmed by phone");
    }
}
