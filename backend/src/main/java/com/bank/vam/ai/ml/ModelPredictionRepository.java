package com.bank.vam.ai.ml;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface ModelPredictionRepository extends JpaRepository<ModelPrediction, UUID> {

    Optional<ModelPrediction> findFirstByModelAndSubjectTypeAndSubjectIdOrderByCreatedAtDesc(
            String model, String subjectType, UUID subjectId);
}
