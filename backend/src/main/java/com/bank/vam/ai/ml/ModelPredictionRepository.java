package com.bank.vam.ai.ml;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.UUID;

public interface ModelPredictionRepository extends JpaRepository<ModelPrediction, UUID> {

    Optional<ModelPrediction> findFirstByModelAndSubjectTypeAndSubjectIdOrderByCreatedAtDesc(
            String model, String subjectType, UUID subjectId);

    @Query("select p.subjectId from ModelPrediction p where p.model = :model and p.createdAt >= :since")
    Set<UUID> subjectsSince(@Param("model") String model, @Param("since") LocalDateTime since);
}
