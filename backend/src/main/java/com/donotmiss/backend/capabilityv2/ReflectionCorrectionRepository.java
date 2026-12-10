package com.donotmiss.backend.capabilityv2;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ReflectionCorrectionRepository extends JpaRepository<ReflectionCorrectionEntity, Long> {
    Optional<ReflectionCorrectionEntity> findByRecordId(Long recordId);

    List<ReflectionCorrectionEntity> findTop50ByStatusInAndProcessAfterLessThanEqualOrderByProcessAfterAsc(
            Collection<ReflectionCorrectionEntity.Status> statuses, Instant now);

    long countByStatusIn(Collection<ReflectionCorrectionEntity.Status> statuses);
}
