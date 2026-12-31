package com.sairo.be.domain.office.service;

import com.sairo.be.global.port.ContractAssignments;
import com.sairo.be.global.port.MemberWorkHandover;
import com.sairo.be.global.port.MemberWorkHandover.WorkKind;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 구성원의 진행 중 고객·매물·업무·계약·방문 조율을 사무소의 승인된 대표에게 넘긴다(MEMBER-05, SETTING-02 ③). 대표가 없거나(사무소 종료 뒤) 대상이 대표
 * 본인이면 넘기지 않는다.
 */
@Profile("!migrate")
@Service
public class MemberWorkHandoverService {

  private final JdbcClient jdbcClient;
  private final ContractAssignments contractAssignments;
  private final List<MemberWorkHandover> handovers;

  public MemberWorkHandoverService(
      JdbcClient jdbcClient,
      ContractAssignments contractAssignments,
      List<MemberWorkHandover> handovers) {
    this.jdbcClient = jdbcClient;
    this.contractAssignments = contractAssignments;
    this.handovers = handovers;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public int handOverToOwner(Long officeId, Long fromMembershipId, Instant now) {
    return handOverToOwner(officeId, fromMembershipId, fromMembershipId, now);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public int handOverToOwner(
      Long officeId, Long fromMembershipId, Long actorMembershipId, Instant now) {
    // 소속 정지·회수·강등·탈퇴 때만 공동 담당을 거둔다. 지정 인계는 별도 공유를 유지한다.
    jdbcClient
        .sql(
            """
            WITH removed AS (
              DELETE FROM work_share
              WHERE office_id = :office AND membership_id = :member
              RETURNING office_id, target_type, target_id, membership_id
            )
            INSERT INTO work_assignment_event
              (office_id, target_type, target_id, action, to_membership_id,
               actor_membership_id, created_at)
            SELECT office_id, target_type, target_id, 'UNSHARE', membership_id, :actor, :now
            FROM removed
            """)
        .param("office", officeId)
        .param("member", fromMembershipId)
        .param("actor", actorMembershipId)
        .param("now", Timestamp.from(now))
        .update();
    int changed = contractAssignments.handOverToOwner(officeId, fromMembershipId, now);
    Optional<Long> owner = ownerMembershipId(officeId);
    if (owner.isEmpty() || owner.get().equals(fromMembershipId)) {
      return changed;
    }
    for (MemberWorkHandover handover : handovers) {
      changed += handover.handOver(officeId, fromMembershipId, owner.get(), now);
    }
    return changed;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Map<WorkKind, Integer> handOverDesignated(
      Long officeId,
      Long fromMembershipId,
      Long toMembershipId,
      Long actorMembershipId,
      Set<WorkKind> kinds,
      Instant now) {
    Map<WorkKind, Integer> changed = new EnumMap<>(WorkKind.class);
    for (MemberWorkHandover handover : handovers) {
      if (kinds.contains(handover.kind())) {
        changed.merge(
            handover.kind(),
            handover.handOverDesignated(
                officeId, fromMembershipId, toMembershipId, actorMembershipId, now),
            Integer::sum);
      }
    }
    return changed;
  }

  public long countOpenContracts(Long officeId, Long membershipId) {
    return contractAssignments.countOpen(officeId, membershipId);
  }

  public long countOpen(WorkKind kind, Long officeId, Long membershipId) {
    return handovers.stream()
        .filter(handover -> handover.kind() == kind)
        .mapToLong(handover -> handover.countOpen(officeId, membershipId))
        .sum();
  }

  private Optional<Long> ownerMembershipId(Long officeId) {
    return jdbcClient
        .sql(
            "SELECT id FROM office_membership WHERE office_id = :office AND role = 'OWNER' AND"
                + " status = 'APPROVED'")
        .param("office", officeId)
        .query(Long.class)
        .optional();
  }
}
