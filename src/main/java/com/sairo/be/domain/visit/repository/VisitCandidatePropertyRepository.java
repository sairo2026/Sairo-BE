package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VisitCandidatePropertyRepository
    extends JpaRepository<VisitCandidateProperty, Long> {

  List<VisitCandidateProperty> findByCoordinationIdOrderBySortOrderAscIdAsc(Long coordinationId);

  Optional<VisitCandidateProperty> findByIdAndCoordinationId(Long id, Long coordinationId);

  List<VisitCandidateProperty> findByCoordinationIdAndSkippedAtIsNullOrderBySortOrderAscIdAsc(
      Long coordinationId);

  long countByCoordinationIdAndSkippedAtIsNull(Long coordinationId);

  boolean existsByIdAndSkippedAtIsNotNull(Long id);

  boolean existsByCoordinationIdAndPropertyId(Long coordinationId, Long propertyId);
}
