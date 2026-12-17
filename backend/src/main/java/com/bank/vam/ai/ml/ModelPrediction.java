package com.bank.vam.ai.ml;

import com.bank.vam.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Every verdict a model gave, kept with what actually happened afterwards ({@link #outcome}). The outcome is the
 * point: these rows, labelled by events (paid on this date, payment returned, confirmed fraud), are the training set
 * a real model will be fitted on. Schema comes from ddl-auto, like every other entity.
 */
@Entity
@Table(name = "model_prediction", indexes = {
        @Index(name = "idx_model_prediction_subject", columnList = "subject_type, subject_id"),
        @Index(name = "idx_model_prediction_model", columnList = "model, created_at")
})
@Getter
@Setter
@NoArgsConstructor
public class ModelPrediction extends BaseEntity {

    @Column(name = "model", length = 60, nullable = false)
    private String model;

    @Column(name = "model_version", length = 40, nullable = false)
    private String modelVersion;

    /** What was scored, e.g. {@code "PAYABLE"}, {@code "RECEIVABLE"}, {@code "TRANSACTION"}. */
    @Column(name = "subject_type", length = 40, nullable = false)
    private String subjectType;

    @Column(name = "subject_id", nullable = false)
    private UUID subjectId;

    @Column(name = "score", precision = 6, scale = 4, nullable = false)
    private BigDecimal score;

    @Enumerated(EnumType.STRING)
    @Column(name = "band", length = 10, nullable = false)
    private ModelVerdict.Band band;

    /** The verdict's reasons, as shown to the user. */
    @Column(name = "reasons", columnDefinition = "jsonb", nullable = false)
    @JdbcTypeCode(SqlTypes.JSON)
    private String reasons;

    /** The inputs the score was computed from — what a trained model would be fitted on. */
    @Column(name = "features", columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    private String features;

    /** What actually happened, filled in later by whoever learns it, e.g. {@code "PAID_LATE:12"}, {@code "RETURNED"}. */
    @Column(name = "outcome", length = 60)
    private String outcome;

    @Column(name = "outcome_at")
    private LocalDateTime outcomeAt;
}
