package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.PropertyCreateResponse;
import com.sairo.be.domain.property.dto.response.PropertyUpdateResponse;
import com.sairo.be.domain.property.entity.EntityLifecycleEvent;
import com.sairo.be.domain.property.entity.LifecycleCreationSource;
import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.entity.PropertyAttributes;
import com.sairo.be.domain.property.entity.PropertyCategory;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.EntityLifecycleEventRepository;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.RecordChangeEvents;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

@Profile("!migrate")
@Service
public class PropertyCommandService {

  public static final String IMPORT_DUPLICATE_REASON = "데이터 이전으로 등록한 매물";
  static final String MANAGER_MESSAGE = "매물 담당자로 지정됐습니다.";

  private final PropertyRepository propertyRepository;
  private final EntityLifecycleEventRepository lifecycleEventRepository;
  private final PropertyReadRepository readRepository;
  private final PropertyGuard guard;
  private final RecordChangeEvents changeEvents;
  private final PropertyViewAssembler assembler;
  private final NotificationPublisher notificationPublisher;
  private final IdempotentRequests idempotentRequests;
  private final OfficeMembershipLock officeLock;
  private final WorkAssignmentEvents assignmentEvents;
  private final RecordScope recordScope;
  private final Clock clock;

  public PropertyCommandService(
      PropertyRepository propertyRepository,
      EntityLifecycleEventRepository lifecycleEventRepository,
      PropertyReadRepository readRepository,
      PropertyGuard guard,
      RecordChangeEvents changeEvents,
      PropertyViewAssembler assembler,
      NotificationPublisher notificationPublisher,
      IdempotentRequests idempotentRequests,
      OfficeMembershipLock officeLock,
      WorkAssignmentEvents assignmentEvents,
      RecordScope recordScope,
      Clock clock) {
    this.propertyRepository = propertyRepository;
    this.lifecycleEventRepository = lifecycleEventRepository;
    this.readRepository = readRepository;
    this.guard = guard;
    this.changeEvents = changeEvents;
    this.assembler = assembler;
    this.notificationPublisher = notificationPublisher;
    this.idempotentRequests = idempotentRequests;
    this.officeLock = officeLock;
    this.assignmentEvents = assignmentEvents;
    this.recordScope = recordScope;
    this.clock = clock;
  }

  @Transactional
  public PropertyCreateResponse create(
      StaffPrincipal principal, JsonNode body, String idempotencyKey) {
    return idempotentRequests.execute(
        principal,
        "POST /api/properties",
        idempotencyKey,
        body,
        PropertyCreateResponse.class,
        () -> register(principal, body, LifecycleCreationSource.MANUAL));
  }

  @Transactional
  public PropertyCreateResponse createImported(StaffPrincipal principal, JsonNode body) {
    return register(principal, body, LifecycleCreationSource.IMPORT);
  }

  @Transactional
  public PropertyCreateResponse createQuick(
      StaffPrincipal principal, String name, Long categoryId, String memo) {
    PropertyCategory category =
        categoryId == null
            ? guard.unclassifiedCategory()
            : guard.requireUsableCategory(principal.officeId(), categoryId);
    var body =
        JsonNodeFactory.instance
            .objectNode()
            .put("name", name)
            .put("categoryId", category.getId())
            .put("managingMembershipId", principal.membershipId());
    if (memo != null) {
      body.put("memo", memo);
    }
    return register(principal, body, LifecycleCreationSource.MANUAL, category);
  }

  private PropertyCreateResponse register(
      StaffPrincipal principal, JsonNode body, LifecycleCreationSource creationSource) {
    return register(principal, body, creationSource, null);
  }

  private PropertyCreateResponse register(
      StaffPrincipal principal,
      JsonNode body,
      LifecycleCreationSource creationSource,
      PropertyCategory resolvedCategory) {
    PropertyInputParser.Parsed parsed = PropertyInputParser.parseCreate(body);
    PropertyAttributes attributes = PropertyInputParser.initial(parsed.values());
    PropertyInputParser.validateCombination(attributes);
    PropertyCategory category =
        resolvedCategory != null
            ? resolvedCategory
            : guard.requireUsableCategory(principal.officeId(), parsed.categoryId());
    boolean importing = creationSource == LifecycleCreationSource.IMPORT;
    if (importing || attributes.managingMembershipId() != null) {
      officeLock.lockShared(principal.officeId());
    }
    if (importing) {
      Long requested = attributes.managingMembershipId();
      Long manager = requested;
      if (requested == null) {
        manager =
            guard.canManage(principal.officeId(), principal.membershipId())
                ? principal.membershipId()
                : guard.approvedOwner(principal.officeId());
      }
      // An explicitly selected manager who became unavailable must never be replaced silently.
      if (requested != null && !guard.canManage(principal.officeId(), requested)) {
        manager = null;
      }
      attributes =
          PropertyInputParser.merge(
              attributes, java.util.Collections.singletonMap("managingMembershipId", manager));
      attributes = withImportDuplicateReason(principal.officeId(), attributes);
    } else {
      guard.validateManagingMember(principal.officeId(), attributes.managingMembershipId());
      requireDuplicateReason(principal, attributes, null);
    }
    Property draft = Property.draft(principal.officeId(), category.getId(), attributes);
    if (importing && activationComplete(attributes)) {
      draft.activate();
    }
    Property property = propertyRepository.saveAndFlush(draft);
    lifecycleEventRepository.save(
        EntityLifecycleEvent.propertyCreated(
            principal.officeId(),
            property.getId(),
            property.getCreatedAt(),
            principal.membershipId(),
            creationSource));
    return PropertyMapper.toCreateResponse(property);
  }

  private PropertyAttributes withImportDuplicateReason(
      Long officeId, PropertyAttributes attributes) {
    if (attributes.address() == null || attributes.duplicateOverrideReason() != null) {
      return attributes;
    }
    boolean duplicated =
        !readRepository
            .findDuplicates(officeId, attributes.address(), attributes.addressDetail(), null, true)
            .isEmpty();
    if (!duplicated) {
      return attributes;
    }
    return PropertyInputParser.merge(
        attributes, Map.of("duplicateOverrideReason", IMPORT_DUPLICATE_REASON));
  }

  @Transactional
  public PropertyUpdateResponse update(
      StaffPrincipal principal, Long propertyId, long expectedVersion, JsonNode body) {
    PropertyInputParser.Parsed parsed = PropertyInputParser.parsePatch(body);
    if (parsed.has("managingMembershipId") || parsed.activate()) {
      officeLock.lockShared(principal.officeId());
    }
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    guard.requireNotArchived(property);
    guard.requireVersion(property, expectedVersion);
    PropertyAttributes current = property.attributes();
    PropertyAttributes merged = PropertyInputParser.merge(current, parsed.values());
    PropertyInputParser.validateCombination(merged);
    boolean becomesActive = parsed.activate() || property.isActive();
    if (becomesActive && !activationComplete(merged)) {
      throw new BusinessException(ErrorCode.INCOMPLETE_FOR_ACTIVATION);
    }
    if (parsed.activate() && !property.isActive()) {
      guard.requireClassified(property);
    }
    boolean managerChanged =
        parsed.has("managingMembershipId")
            && !Objects.equals(current.managingMembershipId(), merged.managingMembershipId());
    if (managerChanged || parsed.activate()) {
      guard.validateManagingMember(principal.officeId(), merged.managingMembershipId());
    }
    if (parsed.has("address") || parsed.has("addressDetail")) {
      requireDuplicateReason(principal, merged, property.getId());
    }
    Set<String> changed =
        RecordChangeEvents.changed(
            PropertyChangeFields.of(current), PropertyChangeFields.of(merged));
    if (parsed.activate() && !property.isActive()) {
      changed.add("registrationStage");
    }
    if (managerChanged && merged.managingMembershipId() == null) {
      changed.add("managingMembershipId");
    }
    property.applyAttributes(merged);
    if (parsed.activate()) {
      property.activate();
    }
    Property saved = propertyRepository.saveAndFlush(property);
    changeEvents.record(principal, RecordChangeEvents.PROPERTY, saved.getId(), changed);
    if (managerChanged) {
      if (merged.managingMembershipId() != null) {
        assignmentEvents.recordAssignment(
            principal.officeId(),
            "PROPERTY",
            saved.getId(),
            "ASSIGN",
            current.managingMembershipId(),
            merged.managingMembershipId(),
            principal.membershipId(),
            clock.instant());
      }
      notifyManager(principal, saved, merged.managingMembershipId());
    }
    return PropertyMapper.toUpdate(assembler.assemble(saved, false));
  }

  public record Activation(String status, Long version) {}

  /** Caller has verified and locked the import batch and the office membership set. */
  @Transactional
  public Activation activateImported(
      StaffPrincipal principal, Long propertyId, JsonNode row, boolean confirm) {
    Long officeId = principal.officeId();
    Property property = guard.lockProperty(officeId, propertyId);
    guard.requireNotArchived(property);
    Long version = property.getVersion();
    if (property.isActive()) {
      return new Activation("ALREADY_ACTIVE", version);
    }
    if (version != row.get("version").longValue()) {
      return new Activation("VERSION_CONFLICT", version);
    }
    var patch = JsonNodeFactory.instance.objectNode().put("registrationStage", "ACTIVE");
    if (row.hasNonNull("address")) {
      if (property.getAddress() != null
          && !property.getAddress().equals(row.get("address").asString())) {
        return new Activation("ADDRESS_ALREADY_SET", version);
      }
      if (property.getAddress() == null) {
        patch.put("address", row.get("address").asString());
      }
    }
    Long current = property.getManagingMembershipId();
    Long requested =
        row.hasNonNull("managingMembershipId") ? row.get("managingMembershipId").longValue() : null;
    if (current != null && requested != null && !current.equals(requested)) {
      return new Activation("MANAGER_ALREADY_SET", version);
    }
    if (current == null) {
      patch.put("managingMembershipId", requested == null ? principal.membershipId() : requested);
    }
    var attributes =
        PropertyInputParser.merge(
            property.attributes(), PropertyInputParser.parsePatch(patch).values());
    PropertyInputParser.validateCombination(attributes);
    if (attributes.address() == null || attributes.address().isBlank()) {
      return new Activation("ADDRESS_REQUIRED", version);
    }
    if (!guard.canManage(officeId, attributes.managingMembershipId())) {
      return new Activation("MANAGER_UNAVAILABLE", version);
    }
    if (patch.has("address")) {
      requireDuplicateReason(principal, attributes, propertyId);
    }
    if (!confirm) {
      return new Activation("READY", version);
    }
    update(principal, propertyId, version, patch);
    return new Activation("ACTIVATED", property.getVersion());
  }

  private static boolean activationComplete(PropertyAttributes attributes) {
    return attributes.address() != null
        && !attributes.address().isBlank()
        && attributes.managingMembershipId() != null;
  }

  private void notifyManager(StaffPrincipal principal, Property property, Long managerId) {
    if (managerId == null || managerId.equals(principal.membershipId())) {
      return;
    }
    notificationPublisher.publishToMembership(
        managerId,
        new Notice(
            principal.officeId(),
            null,
            "ASSIGNEE_CHANGED",
            MANAGER_MESSAGE,
            "PROPERTY",
            property.getId()));
  }

  private void requireDuplicateReason(
      StaffPrincipal principal, PropertyAttributes attributes, Long excludePropertyId) {
    if (attributes.address() == null || attributes.duplicateOverrideReason() != null) {
      return;
    }
    recordScope.countDuplicateCheck(principal);
    boolean duplicated =
        !readRepository
            .findDuplicates(
                principal.officeId(),
                attributes.address(),
                attributes.addressDetail(),
                excludePropertyId,
                true)
            .isEmpty();
    if (duplicated) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "duplicateOverrideReason",
                  FieldErrorCode.REQUIRED,
                  "같은 주소의 매물이 있어 별도 등록 사유가 필요합니다.")));
    }
  }
}
