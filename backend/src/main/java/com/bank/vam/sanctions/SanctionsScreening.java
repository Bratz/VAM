package com.bank.vam.sanctions;

import com.bank.vam.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.util.Locale;

/**
 * The latest World-Check screening of one name: one row per screened subject, re-used across parties and payments
 * so a name has one World-Check case, and a resolution made there is seen by every payment to it.
 *
 * <p>Its own table rather than more values on {@code parties.sanctions_status}: that column carries a CHECK
 * constraint ddl-auto never widens (tasks/lessons.md), and "screening unavailable" is a fact about a check, not about
 * a party.
 */
@Entity
@Table(name = "sanctions_screening", uniqueConstraints = @UniqueConstraint(name = "uq_sanctions_screening_subject",
        columnNames = "subject_key"))
@Getter
@Setter
@NoArgsConstructor
public class SanctionsScreening extends BaseEntity {

    public enum Outcome {
        /** No match. */
        CLEAR,
        /** Matches, every one resolved FALSE in World-Check: payments go through. */
        FALSE_POSITIVE,
        /** At least one match not yet resolved (or resolved POSSIBLE / UNSPECIFIED): payments are blocked. */
        POTENTIAL_MATCH,
        /** A match resolved POSITIVE in World-Check: payments are blocked. */
        CONFIRMED_MATCH,
        /** World-Check could not be reached or refused the call: payments are blocked (fail closed). */
        UNAVAILABLE;

        public boolean blocksPayment() {
            return this == POTENTIAL_MATCH || this == CONFIRMED_MATCH || this == UNAVAILABLE;
        }
    }

    /** The name as matched: trimmed, single-spaced, upper case. */
    @Column(name = "subject_key", length = 300, nullable = false)
    private String subjectKey;

    @Column(name = "name", length = 300, nullable = false)
    private String name;

    @Column(name = "world_check_case_system_id", length = 100)
    private String caseSystemId;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", length = 20, nullable = false)
    private Outcome outcome;

    /** The matches as World-Check returned them (strength, term, categories, resolution), for the screen and audit. */
    @Column(name = "matches", columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    private String matches;

    @Column(name = "error", length = 500)
    private String error;

    @Column(name = "checked_at", nullable = false)
    private LocalDateTime checkedAt;

    public static String keyOf(String name) {
        return name == null ? "" : name.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }
}
