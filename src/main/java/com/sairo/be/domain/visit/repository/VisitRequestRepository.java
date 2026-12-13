package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.visit.entity.RequestKind;
import com.sairo.be.domain.visit.entity.RequestStatus;
import com.sairo.be.domain.visit.entity.VisitRequest;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface VisitRequestRepository extends JpaRepository<VisitRequest, Long> {

  Optional<VisitRequest> findByIdAndApplicantOfficeId(Long id, Long applicantOfficeId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select r from VisitRequest r where r.id = :id")
  Optional<VisitRequest> findForUpdate(@Param("id") Long id);

  List<VisitRequest> findByCoordinationIdOrderBySubmittedAtDescIdDesc(Long coordinationId);

  List<VisitRequest> findByCoordinationIdAndStatusOrderBySubmittedAtDescIdDesc(
      Long coordinationId, RequestStatus status);

  boolean existsByCandidatePropertyIdAndStatusIn(
      Long candidatePropertyId, Collection<RequestStatus> statuses);

  long countByApplicantMembershipIdAndStatusIn(
      Long applicantMembershipId, Collection<RequestStatus> statuses);

  long countByApprovalIdAndStatusIn(Long approvalId, Collection<RequestStatus> statuses);

  @Query(
      value =
          """
          SELECT EXISTS (
            SELECT 1 FROM visit_request r
            JOIN visit_coordination c ON c.id = r.coordination_id
            WHERE r.approval_id = :approvalId AND r.property_id = :propertyId
              AND r.property_office_id = :officeId
              AND ((r.status IN ('PENDING', 'SELECTED')
                    AND r.requested_end_at > :now AND c.period_end_date >= :today
                    AND c.status NOT IN ('CANCELLED', 'VISIT_COMPLETED', 'VISIT_INCOMPLETE'))
                OR (r.status = 'CONFIRMED' AND EXISTS (
                  SELECT 1 FROM visit_schedule_item i WHERE i.confirmed_request_id = r.id
                    AND i.result = 'SCHEDULED' AND i.scheduled_end_at > :now)))
          )
          """,
      nativeQuery = true)
  boolean hasCurrentApproverVisit(
      @Param("approvalId") Long approvalId,
      @Param("propertyId") Long propertyId,
      @Param("officeId") Long officeId,
      @Param("now") Instant now,
      @Param("today") LocalDate today);

  long countByCoordinationIdAndRequestKindAndStatusIn(
      Long coordinationId, RequestKind requestKind, Collection<RequestStatus> statuses);
}
