package com.bank.vam.sanctions;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface SanctionsScreeningRepository extends JpaRepository<SanctionsScreening, UUID> {

    Optional<SanctionsScreening> findBySubjectKey(String subjectKey);
}
