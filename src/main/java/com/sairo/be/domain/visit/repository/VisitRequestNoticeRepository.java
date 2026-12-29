package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.visit.entity.VisitRequestNotice;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface VisitRequestNoticeRepository extends JpaRepository<VisitRequestNotice, Long> {

  List<VisitRequestNotice> findByRecipientMembershipIdOrderByCreatedAtDescIdDesc(
      Long recipientMembershipId, Pageable pageable);

  List<VisitRequestNotice> findByRecipientMembershipIdAndReadAtIsNullOrderByCreatedAtDescIdDesc(
      Long recipientMembershipId, Pageable pageable);

  long countByRecipientMembershipId(Long recipientMembershipId);

  long countByRecipientMembershipIdAndReadAtIsNull(Long recipientMembershipId);

  @Modifying
  @Query(
      "update VisitRequestNotice n set n.readAt = :at"
          + " where n.recipientMembershipId = :membershipId and n.readAt is null")
  int markAllRead(@Param("membershipId") Long membershipId, @Param("at") Instant at);

  String MANAGED =
      " n.recipientMembershipId = :membershipId and exists (select 1 from VisitRequest r join"
          + " VisitCoordination c on c.id = r.coordinationId where r.id = n.requestId and"
          + " c.managerMembershipId = :membershipId)";

  @Query(
      "select n from VisitRequestNotice n where (:unreadOnly = false or n.readAt is null) and"
          + MANAGED
          + " order by n.createdAt desc, n.id desc")
  List<VisitRequestNotice> findManaged(
      @Param("membershipId") Long membershipId,
      @Param("unreadOnly") boolean unreadOnly,
      Pageable pageable);

  @Query(
      "select count(n) from VisitRequestNotice n where (:unreadOnly = false or n.readAt is null)"
          + " and"
          + MANAGED)
  long countManaged(
      @Param("membershipId") Long membershipId, @Param("unreadOnly") boolean unreadOnly);

  @Modifying
  @Query("update VisitRequestNotice n set n.readAt = :at where n.readAt is null and" + MANAGED)
  int markManagedRead(@Param("membershipId") Long membershipId, @Param("at") Instant at);

  @Query("select n from VisitRequestNotice n where n.id = :id and" + MANAGED)
  Optional<VisitRequestNotice> findManagedById(
      @Param("id") Long id, @Param("membershipId") Long membershipId);

  Optional<VisitRequestNotice> findByIdAndRecipientMembershipId(
      Long id, Long recipientMembershipId);
}
