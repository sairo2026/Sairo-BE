package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.legal.dto.response.DeletionEffectResponse;
import com.sairo.be.domain.legal.dto.response.DeletionEffectResponse.Effect;
import com.sairo.be.domain.legal.dto.response.DeletionEffectResponse.Link;
import com.sairo.be.domain.legal.repository.DeletionEffectRepository;
import com.sairo.be.domain.legal.repository.DeletionEffectRepository.Target;
import com.sairo.be.domain.property.repository.PropertyArchiveRepository;
import com.sairo.be.domain.property.service.WorkEditService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.SharedTaskVisibility;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class DeletionEffectService {

  private static final int COUNT_CAP = 100;

  private static final String DELETE_MESSAGE =
      "연결된 기록이 없어 영구 삭제됩니다. 삭제하면 되돌릴 수 없고, 백업에서 한 건만 골라 복구할 수 없습니다.";
  private static final String CUSTOMER_ARCHIVE_MESSAGE =
      "보관됩니다. 목록에서 빠지고 연결된 기록은 그대로 남습니다. 보관 목록에서 복원할 수 있습니다.";
  private static final String PROPERTY_ARCHIVE_MESSAGE =
      "보관됩니다. 목록에서 빠지고 연결된 기록은 그대로 남습니다. 보관 목록에서 복원할 수 있지만, 다른 사무소에 준 방문 신청 허용은 다시 주어야 합니다.";
  private static final String OTHER_LINKS_MESSAGE = "다른 연결된 기록이 있어 ";
  private static final String PENDING_REQUEST_MESSAGE =
      " 다른 사무소가 보낸 대기 중인 방문 신청은 만료되며 복원해도 되살아나지 않습니다.";
  private static final String PENDING_REQUEST_ROWS =
      "SELECT 1 FROM visit_request vr JOIN visit_property_apply_grant g ON g.id ="
          + " vr.access_grant_id WHERE g.property_id = :id AND g.revoked_at IS NULL AND"
          + " (g.expires_at IS NULL OR g.expires_at > now()) AND vr.status = 'PENDING'";
  private static final String ARCHIVED_MESSAGE = "이미 보관된 기록입니다. 복원할 수 있습니다.";
  private static final String PROPERTY_BLOCKED_MESSAGE =
      "진행 중인 방문이나 체결된 계약이 있어 삭제하거나 보관할 수 없습니다. 먼저 정리해 주세요.";
  private static final String CUSTOMER_MERGED_MESSAGE = "다른 고객으로 합쳐진 기록이라 따로 삭제하거나 보관할 수 없습니다.";

  private static final String OTHER_LINKS_BLOCKED_MESSAGE = "다른 연결된 기록이 있어 삭제하거나 보관할 수 없습니다.";
  private static final String CUSTOMER_ARCHIVE_WITHOUT_RESTORE_MESSAGE =
      "보관됩니다. 목록에서 빠지고 연결된 기록은 그대로 남습니다. 지금은 고객 정보 저장이 제한되어 보관한 뒤 복원할 수 없습니다. 사무소의 재위탁 동의 상태를 확인해 주세요.";
  private static final String ARCHIVED_WITHOUT_RESTORE_MESSAGE =
      "이미 보관된 기록입니다. 지금은 고객 정보 저장이 제한되어 복원할 수 없습니다. 사무소의 재위탁 동의 상태를 확인해 주세요.";

  private static final String INCOMING_REQUEST =
      "EXISTS (SELECT 1 FROM visit_request vr WHERE vr.property_id = :id AND"
          + " vr.candidate_property_id = cp.id AND vr.status <> 'SELECTED')";
  private static final String PROPERTY_TASK_ROWS =
      "SELECT 1 FROM task t WHERE t.office_id = :officeId AND t.related_property_id = :id";

  private record Source(String type, String label, String rows) {}

  private static final List<Source> PROPERTY_BLOCKERS =
      List.of(
          new Source(
              "ACTIVE_VISIT",
              "진행 중인 방문",
              "SELECT cp.coordination_id FROM visit_candidate_property cp JOIN visit_coordination"
                  + " vc ON vc.id = cp.coordination_id WHERE cp.property_id = :id AND vc.office_id"
                  + " = :officeId AND vc.status NOT IN ('VISIT_COMPLETED','VISIT_INCOMPLETE',"
                  + "'CANCELLED') UNION SELECT cp.coordination_id FROM visit_candidate_property cp"
                  + " JOIN visit_schedule_item s ON s.coordination_id = cp.coordination_id AND"
                  + " s.candidate_property_id = cp.id WHERE cp.property_id = :id AND s.result ="
                  + " 'SCHEDULED' AND (cp.office_id = :officeId OR "
                  + INCOMING_REQUEST
                  + ")"),
          new Source(
              "SIGNED_CONTRACT",
              "체결된 계약",
              "SELECT 1 FROM contract WHERE office_id = :officeId AND property_id = :id AND"
                  + " contract_status = 'SIGNED'"));

  private static final List<Source> PROPERTY_LINKS =
      List.of(
          new Source(
              "VISIT",
              "방문",
              "SELECT 1 FROM visit_candidate_property cp JOIN visit_coordination vc ON vc.id ="
                  + " cp.coordination_id WHERE cp.property_id = :id AND (vc.office_id = :officeId"
                  + " OR "
                  + INCOMING_REQUEST
                  + ")"),
          new Source(
              "CONTRACT",
              "계약",
              "SELECT 1 FROM contract WHERE office_id = :officeId AND property_id = :id"),
          new Source(
              "OWNER_OCCUPANT",
              "소유자·점유자",
              "SELECT 1 FROM property_owner_occupant WHERE property_id = :id"),
          new Source(
              "INTERESTED_CUSTOMER",
              "관심 고객",
              "SELECT 1 FROM customer_property_interest WHERE property_id = :id"),
          new Source(
              "VISIT_APPROVAL",
              "방문 승인",
              "SELECT 1 FROM property_access_approval WHERE property_id = :id"),
          new Source(
              "VISIT_GRANT",
              "방문 신청 허용",
              "SELECT 1 FROM visit_property_apply_grant WHERE property_id = :id"),
          new Source("TASK", "할 일", PROPERTY_TASK_ROWS),
          new Source(
              "CONTACT_RECORD",
              "방문 연락 기록",
              "SELECT 1 FROM visit_contact_record WHERE office_id = :officeId AND property_id ="
                  + " :id"));

  private static final List<Source> CUSTOMER_LINKS =
      List.of(
          new Source("VISIT", "방문", "SELECT 1 FROM visit_coordination WHERE customer_id IN (:ids)"),
          new Source(
              "CONTRACT",
              "계약",
              "SELECT DISTINCT cp.contract_id FROM contract_party cp JOIN contract c ON c.id ="
                  + " cp.contract_id AND c.office_id = :officeId WHERE cp.customer_id IN (:ids)"),
          new Source(
              "OWNER_OCCUPANT",
              "소유·점유 매물",
              "SELECT 1 FROM property_owner_occupant WHERE customer_id IN (:ids)"),
          new Source(
              "INTERESTED_PROPERTY",
              "관심 매물",
              "SELECT 1 FROM customer_property_interest WHERE customer_id IN (:ids)"),
          new Source(
              "DEMAND_CONDITION",
              "희망 조건",
              "SELECT 1 FROM customer_demand_condition WHERE customer_id IN (:ids)"),
          new Source(
              "CONSULTATION",
              "상담 기록",
              "SELECT 1 FROM customer_consultation WHERE customer_id IN (:ids)"),
          new Source(
              "TASK",
              "할 일",
              "SELECT 1 FROM task t WHERE t.office_id = :officeId AND t.related_customer_id IN (:ids)"),
          new Source(
              "MERGED_CUSTOMER",
              "합쳐진 고객",
              "SELECT 1 FROM customer_merge_log WHERE office_id = :officeId AND merged_office_id ="
                  + " :officeId AND primary_customer_id IN (:ids)"));

  private final DeletionEffectRepository repository;
  private final PropertyArchiveRepository propertyArchive;
  private final CustomerReadRepository customers;
  private final WorkEditService edits;
  private final OfficeWriteRestriction writeRestriction;
  private final OfficeConsentRestriction consentRestriction;

  public DeletionEffectService(
      DeletionEffectRepository repository,
      PropertyArchiveRepository propertyArchive,
      CustomerReadRepository customers,
      WorkEditService edits,
      OfficeWriteRestriction writeRestriction,
      OfficeConsentRestriction consentRestriction) {
    this.repository = repository;
    this.propertyArchive = propertyArchive;
    this.customers = customers;
    this.edits = edits;
    this.writeRestriction = writeRestriction;
    this.consentRestriction = consentRestriction;
  }

  public DeletionEffectResponse property(StaffPrincipal principal, long propertyId) {
    long officeId = principal.officeId();
    requireWritable(officeId);
    Target target =
        repository
            .findProperty(officeId, propertyId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    edits.requireEditor(principal, "PROPERTY", propertyId, target.managerId(), true);
    Map<String, Object> params = Map.of("id", propertyId, "officeId", officeId);
    List<Link> links = links(PROPERTY_LINKS, params, principal);
    if (target.archived()) {
      return archived(target, links, true);
    }
    if (propertyArchive.hasActiveCoordination(officeId, propertyId)
        || propertyArchive.hasSignedContract(officeId, propertyId)) {
      List<Link> blockers = links(PROPERTY_BLOCKERS, params, principal);
      return new DeletionEffectResponse(
          Effect.BLOCKED,
          target.version(),
          false,
          blockers.isEmpty() ? OTHER_LINKS_BLOCKED_MESSAGE : PROPERTY_BLOCKED_MESSAGE,
          blockers,
          links);
    }
    if (target.draft() && !propertyArchive.hasReferences(officeId, propertyId)) {
      return deleted(target);
    }
    boolean hiddenLinks =
        links.isEmpty() && (target.draft() || repository.count(PROPERTY_TASK_ROWS, params, 1) > 0);
    boolean pendingRequests = repository.count(PENDING_REQUEST_ROWS, params, 1) > 0;
    return new DeletionEffectResponse(
        Effect.ARCHIVE,
        target.version(),
        true,
        (hiddenLinks ? OTHER_LINKS_MESSAGE : "")
            + PROPERTY_ARCHIVE_MESSAGE
            + (pendingRequests ? PENDING_REQUEST_MESSAGE : ""),
        List.of(),
        links);
  }

  public DeletionEffectResponse customer(StaffPrincipal principal, long customerId) {
    long officeId = principal.officeId();
    requireWritable(officeId);
    Target target =
        repository
            .findCustomer(officeId, customerId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    edits.requireEditor(principal, "CUSTOMER", customerId, target.managerId(), true);
    if (target.merged()) {
      return new DeletionEffectResponse(
          Effect.BLOCKED,
          target.version(),
          false,
          target.mergedInOffice() ? CUSTOMER_MERGED_MESSAGE : OTHER_LINKS_BLOCKED_MESSAGE,
          target.mergedInOffice()
              ? List.of(new Link("MERGED_INTO_OTHER", "합쳐진 고객", 1, false))
              : List.of(),
          List.of());
    }
    List<Long> members = customers.mergedSet(officeId, customerId);
    List<Link> links =
        links(CUSTOMER_LINKS, Map.of("ids", members, "officeId", officeId), principal);
    boolean restorable = !consentRestriction.customerDataWriteBlocked(officeId);
    if (target.archived()) {
      return archived(target, links, restorable);
    }
    if (customers.isDeletable(members)) {
      return deleted(target);
    }
    return new DeletionEffectResponse(
        Effect.ARCHIVE,
        target.version(),
        restorable,
        (links.isEmpty() ? OTHER_LINKS_MESSAGE : "")
            + (restorable ? CUSTOMER_ARCHIVE_MESSAGE : CUSTOMER_ARCHIVE_WITHOUT_RESTORE_MESSAGE),
        List.of(),
        links);
  }

  private void requireWritable(long officeId) {
    if (writeRestriction.businessDataWriteBlocked(officeId)) {
      throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
    }
  }

  private List<Link> links(List<Source> sources, Map<String, ?> targets, StaffPrincipal principal) {
    Long taskViewer = principal.role() == StaffRole.OWNER ? null : principal.membershipId();
    Map<String, Object> params = new HashMap<>(targets);
    params.put("taskViewer", taskViewer);
    List<Link> found = new ArrayList<>();
    for (Source source : sources) {
      String rows =
          "TASK".equals(source.type())
              ? source.rows() + SharedTaskVisibility.condition(taskViewer)
              : source.rows();
      int count = repository.count(rows, params, COUNT_CAP + 1);
      if (count > 0) {
        found.add(
            new Link(source.type(), source.label(), Math.min(count, COUNT_CAP), count > COUNT_CAP));
      }
    }
    return List.copyOf(found);
  }

  private static DeletionEffectResponse archived(
      Target target, List<Link> links, boolean restorable) {
    return new DeletionEffectResponse(
        Effect.ALREADY_ARCHIVED,
        target.version(),
        restorable,
        restorable ? ARCHIVED_MESSAGE : ARCHIVED_WITHOUT_RESTORE_MESSAGE,
        List.of(),
        links);
  }

  private static DeletionEffectResponse deleted(Target target) {
    return new DeletionEffectResponse(
        Effect.DELETE, target.version(), false, DELETE_MESSAGE, List.of(), List.of());
  }
}
