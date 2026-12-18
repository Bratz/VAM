package com.bank.vam.ai.ml;

import com.bank.vam.entity.Transaction;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** The facts the payment risk score reads: this corporate's past payments, and where its entities and counterparties are. */
public interface PaymentRiskQueries extends Repository<Transaction, UUID> {

    /** One past payment: its legs grouped by correlation id, so a three-leg POBO payment counts once. */
    interface PastPayment {
        String getAccount();
        BigDecimal getAmount();
        String getCurrency();
        LocalDateTime getAt();
    }

    /**
     * Completed outgoing payments from {@code corporateId} to a beneficiary, matched on the name as
     * {@code SanctionsScreening.keyOf} normalises it (trimmed, single-spaced, upper case).
     */
    @Query(value = """
            SELECT MAX(beneficiary_account) AS account, MAX(amount) AS amount, MAX(currency_code) AS currency,
                   MIN(created_at) AS at
            FROM va_movements
            WHERE corporate_id = :corporateId
              AND movement_type IN ('DEBIT', 'POBO_DEBIT')
              AND status = 'COMPLETED'
              AND UPPER(REGEXP_REPLACE(TRIM(beneficiary_name), '\\s+', ' ', 'g')) = :nameKey
            GROUP BY COALESCE(correlation_id, CAST(id AS varchar))
            """, nativeQuery = true)
    List<PastPayment> paymentsTo(@Param("corporateId") UUID corporateId, @Param("nameKey") String nameKey);

    /**
     * Countries of the corporate's legal entities and of its other counterparties (ISO codes as stored, upper-cased).
     * The party being paid ({@code nameKey}) is left out: its own record would otherwise make its country "known".
     */
    @Query(value = """
            SELECT DISTINCT UPPER(country_code) FROM legal_entities WHERE corporate_id = :corporateId AND country_code IS NOT NULL
            UNION
            SELECT DISTINCT UPPER(country) FROM parties WHERE corporate_id = :corporateId AND country IS NOT NULL
              AND UPPER(REGEXP_REPLACE(TRIM(legal_name), '\\s+', ' ', 'g')) <> :nameKey
            """, nativeQuery = true)
    List<String> knownCountries(@Param("corporateId") UUID corporateId, @Param("nameKey") String nameKey);
}
