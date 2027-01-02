package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ImportBatchRepository extends JpaRepository<ImportBatch, Long> {

  Optional<ImportBatch> findByIdAndOfficeId(Long id, Long officeId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select b from ImportBatch b where b.id = :id and b.officeId = :officeId")
  Optional<ImportBatch> findForUpdate(@Param("id") Long id, @Param("officeId") Long officeId);

  @Query("select b.updatedAt from ImportBatch b where b.id = :id")
  java.time.Instant findUpdatedAtById(@Param("id") Long id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select b from ImportBatch b where b.id = :id")
  Optional<ImportBatch> findForUpdateById(@Param("id") Long id);

  @Query("select b from ImportBatch b where b.officeId = :officeId order by b.id desc")
  List<ImportBatch> findRecent(@Param("officeId") Long officeId, Pageable pageable);

  List<ImportBatch> findBySessionIdAndIdGreaterThanOrderById(
      Long sessionId, Long after, Limit limit);

  List<ImportBatch> findBySessionIdAndTargetTypeNotAndIdGreaterThanOrderById(
      Long sessionId, ImportTargetType excluded, Long after, Limit limit);

  long countByOfficeId(Long officeId);

  long countByOfficeIdAndUploadedByMembershipId(Long officeId, Long uploadedByMembershipId);

  long countByOfficeIdAndUploadedByMembershipIdAndTargetTypeNot(
      Long officeId, Long uploadedByMembershipId, ImportTargetType excluded);

  List<ImportBatch> findByOfficeIdAndUploadedByMembershipIdAndTargetTypeNotOrderByIdDesc(
      Long officeId, Long uploadedByMembershipId, ImportTargetType excluded, Pageable pageable);

  List<ImportBatch> findByOfficeIdAndUploadedByMembershipIdOrderByIdDesc(
      Long officeId, Long uploadedByMembershipId, Pageable pageable);

  @Query(
      value =
          "SELECT EXISTS (SELECT FROM office_membership m JOIN app_user u ON u.id = m.user_id"
              + " WHERE m.id = :membershipId AND m.office_id = :officeId AND m.status = 'APPROVED'"
              + " AND m.role IN ('OWNER', 'AGENT') AND u.account_status = 'ACTIVE')",
      nativeQuery = true)
  boolean canBeAssigned(@Param("officeId") long officeId, @Param("membershipId") long membershipId);
}
