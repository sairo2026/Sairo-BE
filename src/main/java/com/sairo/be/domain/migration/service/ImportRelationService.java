package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.customer.entity.OwnerRole;
import com.sairo.be.domain.customer.repository.OwnerOccupantRepository;
import com.sairo.be.domain.customer.service.CustomerGuard;
import com.sairo.be.domain.customer.service.CustomerLinkService;
import com.sairo.be.domain.migration.dto.request.RelationRecoveryRequest;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportRecordLink;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportRecordLinkRepository;
import com.sairo.be.domain.property.service.PropertyGuard;
import com.sairo.be.domain.property.service.WorkEditService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.OfficeMembershipLock;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

@Profile("!migrate")
@Service
public class ImportRelationService {
  private static final String PREVIEW = "IMPORT_RELATION_PREVIEW";
  private static final String CONFIRM = "IMPORT_RELATION_CONFIRM";
  private static final String SOURCE = "IMPORT_RELATION_SOURCE";

  public record RelationPreview(
      @Schema(allowableValues = {"READY", "ALREADY_PRESENT"}) String status,
      String previewToken,
      Instant expiresAt,
      long propertyId,
      long customerId,
      long propertyVersion,
      long customerVersion,
      String role,
      LocalDate startDate,
      @Schema(nullable = true) LocalDate endDate) {}

  public record RelationResult(
      @Schema(allowableValues = {"RESTORED", "ALREADY_PRESENT"}) String status,
      long linkId,
      long customerVersion) {}

  private record Target(
      long propertyId,
      long customerId,
      long propertyVersion,
      long customerVersion,
      Long existingId,
      String sourceKey,
      JsonNode evidence) {}

  private final ImportGuard guard;
  private final ImportRecordLinkRepository records;
  private final PropertyGuard properties;
  private final CustomerGuard customers;
  private final OwnerOccupantRepository relations;
  private final CustomerLinkService links;
  private final WorkEditService edits;
  private final OfficeMembershipLock officeLock;
  private final ImportWriteGate gate;
  private final IdempotentRequests requests;
  private final Clock clock;
  private final boolean enabled;

  public ImportRelationService(
      ImportGuard guard,
      ImportRecordLinkRepository records,
      PropertyGuard properties,
      CustomerGuard customers,
      OwnerOccupantRepository relations,
      CustomerLinkService links,
      WorkEditService edits,
      OfficeMembershipLock officeLock,
      ImportWriteGate gate,
      IdempotentRequests requests,
      Clock clock,
      @Value("${sairo.migration.relation-recovery-enabled:false}") boolean enabled) {
    this.guard = guard;
    this.records = records;
    this.properties = properties;
    this.customers = customers;
    this.relations = relations;
    this.links = links;
    this.edits = edits;
    this.officeLock = officeLock;
    this.gate = gate;
    this.requests = requests;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Transactional
  public RelationPreview preview(StaffPrincipal actor, JsonNode body) {
    requireOwner(actor);
    var row = RelationRecoveryInput.read(body);
    Target target = resolve(actor, row);
    String token = UUID.randomUUID().toString();
    return requests.execute(
        actor,
        PREVIEW,
        token,
        target.evidence(),
        RelationPreview.class,
        200,
        () ->
            new RelationPreview(
                target.existingId() == null ? "READY" : "ALREADY_PRESENT",
                token,
                clock.instant().plus(IdempotentRequests.RETENTION),
                target.propertyId(),
                target.customerId(),
                target.propertyVersion(),
                target.customerVersion(),
                row.role(),
                row.startDate(),
                row.endDate()));
  }

  @Transactional
  public RelationResult confirm(StaffPrincipal actor, JsonNode body, String ifMatch) {
    requireOwner(actor);
    var confirmation = RelationRecoveryInput.confirmation(body);
    long version = IfMatchVersion.parse(ifMatch);
    var row = confirmation.relation();
    Target target = resolve(actor, row);
    String token = confirmation.previewToken();
    var preview =
        requests
            .replay(actor, PREVIEW, token, target.evidence(), RelationPreview.class)
            .orElseThrow(
                () ->
                    ImportRequestParser.invalid(
                        "previewToken",
                        FieldErrorCode.INVALID_VALUE,
                        "대표가 같은 사무소에서 원본 관계를 다시 미리 봐 주세요."));
    if (version != preview.customerVersion())
      throw BusinessException.versionConflict(target.customerVersion());
    return requests.execute(
        actor,
        CONFIRM,
        token,
        target.evidence(),
        RelationResult.class,
        200,
        () -> {
          if (target.customerVersion() != version)
            throw BusinessException.versionConflict(target.customerVersion());
          if (target.propertyVersion() != preview.propertyVersion())
            throw BusinessException.versionConflict(target.propertyVersion());
          if (target.existingId() != null) {
            var present =
                new RelationResult(
                    "ALREADY_PRESENT", target.existingId(), target.customerVersion());
            requests.execute(
                actor,
                SOURCE,
                target.sourceKey(),
                target.evidence(),
                RelationResult.class,
                200,
                () -> present);
            return present;
          }
          if (!"READY".equals(preview.status()))
            throw new BusinessException(ErrorCode.INVALID_TRANSITION);
          return requests.execute(
              actor,
              SOURCE,
              target.sourceKey(),
              target.evidence(),
              RelationResult.class,
              200,
              () -> restore(actor, row, target));
        });
  }

  private void requireOwner(StaffPrincipal actor) {
    if (!enabled) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    officeLock.lockShared(actor.officeId());
    guard.requireOwner(actor);
    gate.requireOfficeWritable(actor.officeId());
  }

  private Target resolve(StaffPrincipal actor, RelationRecoveryRequest row) {
    long office = actor.officeId();
    ImportRecordLink property =
        source(office, row.sourceSystem(), ImportTargetType.PROPERTY, row.propertySourceId());
    ImportRecordLink customer =
        source(office, row.sourceSystem(), ImportTargetType.CUSTOMER, row.customerSourceId());
    for (var record :
        List.of(property, customer).stream()
            .sorted(java.util.Comparator.comparing(ImportRecordLink::getBatchId))
            .toList()) {
      var batch = guard.lock(office, record.getBatchId());
      guard.requireNotManagedBySupport(batch.getId());
      guard.requirePermission(actor, batch.getId());
      if (batch.getTargetType() != record.getSourceType()
          || !batch.getSourceSystem().equals(record.getSourceSystem())
          || batch.getStatus() != ImportBatchStatus.COMPLETED) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
    }
    var targetProperty = properties.lockProperty(office, property.getTargetEntityId());
    properties.requireNotArchived(targetProperty);
    if (!targetProperty.isActive())
      throw new BusinessException(ErrorCode.INCOMPLETE_FOR_ACTIVATION);
    var targetCustomer = customers.lock(office, customer.getTargetEntityId());
    customers.requireNotMerged(targetCustomer.getId());
    customers.requireNotArchived(targetCustomer);
    edits.requireEditor(
        actor, "PROPERTY", targetProperty.getId(), targetProperty.getManagingMembershipId(), true);
    edits.requireEditor(
        actor, "CUSTOMER", targetCustomer.getId(), targetCustomer.getManagingMembershipId(), true);
    long propertyId = targetProperty.getId();
    long customerId = targetCustomer.getId();
    Long existing = existing(office, propertyId, customerId, row);
    var evidence =
        JsonNodeFactory.instance
            .arrayNode()
            .add(office)
            .add(row.sourceSystem())
            .add(row.relationSourceId());
    String sourceKey = HmacSupport.sha256Hex(evidence.toString());
    evidence
        .add(row.propertySourceId())
        .add(row.customerSourceId())
        .add(row.role())
        .add(row.startDate().toString())
        .add(Objects.toString(row.endDate(), ""))
        .add(property.getId().longValue())
        .add(customer.getId().longValue())
        .add(propertyId)
        .add(customerId);
    var previous = requests.replay(actor, SOURCE, sourceKey, evidence, RelationResult.class);
    if (previous.isPresent() && !Objects.equals(existing, previous.get().linkId())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return new Target(
        propertyId,
        customerId,
        targetProperty.getVersion(),
        targetCustomer.getVersion(),
        existing,
        sourceKey,
        evidence);
  }

  private ImportRecordLink source(long office, String system, ImportTargetType type, String key) {
    return records
        .findByOfficeIdAndSourceSystemAndSourceTypeAndSourceId(office, system, type, key)
        .filter(record -> record.getTargetEntityType() == type)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private Long existing(
      long office, long propertyId, long customerId, RelationRecoveryRequest row) {
    Long exact = null;
    for (var existing :
        relations.findByOfficeIdAndPropertyIdAndCustomerIdAndRole(
            office, propertyId, customerId, OwnerRole.valueOf(row.role()))) {
      if ((existing.getEndDate() != null && existing.getEndDate().isBefore(row.startDate()))
          || (row.endDate() != null && row.endDate().isBefore(existing.getStartDate()))) continue;
      if (exact != null
          || !existing.getStartDate().equals(row.startDate())
          || !Objects.equals(existing.getEndDate(), row.endDate()))
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      exact = existing.getId();
    }
    return exact;
  }

  private RelationResult restore(StaffPrincipal actor, RelationRecoveryRequest row, Target target) {
    // 기존 연결 서비스가 현재 확인자의 소속과 실제 확인 시각을 남긴다. 이전 확인자는 옮기지 않는다.
    var create =
        JsonNodeFactory.instance
            .objectNode()
            .put("customerId", target.customerId())
            .put("role", row.role())
            .put("startDate", row.startDate().toString());
    var saved = links.createOwnerOccupant(actor, target.propertyId(), create);
    if (row.endDate() != null) {
      var end = JsonNodeFactory.instance.objectNode().put("endDate", row.endDate().toString());
      saved = links.updateOwnerOccupant(actor, saved.linkId(), saved.version(), end);
    }
    return new RelationResult("RESTORED", saved.linkId(), saved.version());
  }
}
