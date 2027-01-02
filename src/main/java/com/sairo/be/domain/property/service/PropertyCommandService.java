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
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Clock;
import java.util.HashMap;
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
  private final PropertyViewAssembler assembler;
  private final NotificationPublisher notificationPublisher;
  private final IdempotentRequests idempotentRequests;
  private final OfficeMembershipLock officeLock;
  private final WorkAssignmentEvents assignmentEvents;
  private final WorkEditService edits;
  private final Clock clock;

  public PropertyCommandService(
      PropertyRepository propertyRepository,
      EntityLifecycleEventRepository lifecycleEventRepository,
      PropertyReadRepository readRepository,
      PropertyGuard guard,
      PropertyViewAssembler assembler,
      NotificationPublisher notificationPublisher,
      IdempotentRequests idempotentRequests,
      OfficeMembershipLock officeLock,
      WorkAssignmentEvents assignmentEvents,
      WorkEditService edits,
      Clock clock) {
    this.propertyRepository = propertyRepository;
    this.lifecycleEventRepository = lifecycleEventRepository;
    this.readRepository = readRepository;
    this.guard = guard;
    this.assembler = assembler;
    this.notificationPublisher = notificationPublisher;
    this.idempotentRequests = idempotentRequests;
    this.officeLock = officeLock;
    this.assignmentEvents = assignmentEvents;
    this.edits = edits;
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
        manager = guard.defaultManager(principal);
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
      requireDuplicateReason(principal.officeId(), attributes, null);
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
    return PropertyMapper.toUpdate(
        assembler.assemble(
            applyPatch(principal, propertyId, expectedVersion, body, true, true), false));
  }

  private Property applyPatch(
      StaffPrincipal principal,
      Long propertyId,
      long expectedVersion,
      JsonNode body,
      boolean notifyManager,
      boolean manualEdit) {
    PropertyInputParser.Parsed parsed = PropertyInputParser.parsePatch(body);
    officeLock.lockShared(principal.officeId());
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    PropertyAttributes current = property.attributes();
    PropertyAttributes merged = PropertyInputParser.merge(current, parsed.values());
    boolean managerChanged =
        !Objects.equals(current.managingMembershipId(), merged.managingMembershipId());
    if (manualEdit) {
      edits.requireEditor(
          principal, "PROPERTY", propertyId, current.managingMembershipId(), managerChanged);
    }
    guard.requireNotArchived(property);
    guard.requireVersion(property, expectedVersion);
    PropertyInputParser.validateCombination(merged);
    boolean becomesActive = parsed.activate() || property.isActive();
    if (becomesActive && !activationComplete(merged)) {
      throw new BusinessException(ErrorCode.INCOMPLETE_FOR_ACTIVATION);
    }
    if (parsed.activate() && !property.isActive()) {
      guard.requireClassified(property);
    }
    boolean wasActive = property.isActive();
    if (managerChanged || parsed.activate()) {
      guard.validateManagingMember(principal.officeId(), merged.managingMembershipId());
    }
    if (parsed.has("address") || parsed.has("addressDetail")) {
      requireDuplicateReason(principal.officeId(), merged, property.getId());
    }
    property.applyAttributes(merged);
    if (parsed.activate()) {
      property.activate();
    }
    Property saved = propertyRepository.saveAndFlush(property);
    if (manualEdit && saved.getVersion() != expectedVersion) {
      var changes = changedFields(current, merged);
      changes.compare("registrationStage", wasActive, saved.isActive());
      edits.record(principal, "PROPERTY", propertyId, saved.getVersion(), changes);
    }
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
      if (notifyManager) {
        notifyManager(principal, saved, merged.managingMembershipId());
      }
    }
    return saved;
  }

  private static WorkEditService.Changes changedFields(
      PropertyAttributes before, PropertyAttributes after) {
    var changes = new WorkEditService.Changes();
    changes.compare("name", before.name(), after.name());
    changes.compare("address", before.address(), after.address());
    changes.compare("addressDetail", before.addressDetail(), after.addressDetail());
    changes.compare("buildingName", before.buildingName(), after.buildingName());
    changes.compare(
        "managingMembershipId", before.managingMembershipId(), after.managingMembershipId());
    changes.compare("exclusiveAreaSqm", before.exclusiveAreaSqm(), after.exclusiveAreaSqm());
    changes.compare("commonAreaSqm", before.commonAreaSqm(), after.commonAreaSqm());
    changes.compare("supplyAreaSqm", before.supplyAreaSqm(), after.supplyAreaSqm());
    changes.compare("landAreaSqm", before.landAreaSqm(), after.landAreaSqm());
    changes.compare("grossFloorAreaSqm", before.grossFloorAreaSqm(), after.grossFloorAreaSqm());
    changes.compare("areaSource", before.areaSource(), after.areaSource());
    changes.compare("areaSourceDate", before.areaSourceDate(), after.areaSourceDate());
    changes.compare("moveInDate", before.moveInDate(), after.moveInDate());
    changes.compare("moveInNegotiable", before.moveInNegotiable(), after.moveInNegotiable());
    changes.compare(
        "maintenanceFeeAmount", before.maintenanceFeeAmount(), after.maintenanceFeeAmount());
    changes.compare(
        "maintenanceFeeItems", before.maintenanceFeeItems(), after.maintenanceFeeItems());
    changes.compare("occupancyStatus", before.occupancyStatus(), after.occupancyStatus());
    changes.compare("description", before.description(), after.description());
    changes.compare("memo", before.memo(), after.memo());
    changes.compare(
        "referenceLeaseEndDate", before.referenceLeaseEndDate(), after.referenceLeaseEndDate());
    changes.compare(
        "referenceLeaseEndSource",
        before.referenceLeaseEndSource(),
        after.referenceLeaseEndSource());
    changes.compare(
        "duplicateOverrideReason",
        before.duplicateOverrideReason(),
        after.duplicateOverrideReason());
    return changes;
  }

  public record Activation(
      String status,
      Long version,
      Long assignedMembershipId,
      String reason,
      List<String> filled,
      String previousAddress) {

    public Activation(String status, Long version) {
      this(status, version, null);
    }

    private Activation(String status, Long version, String reason) {
      this(status, version, null, reason, List.of(), null);
    }
  }

  /** Caller has verified and locked the import batch and the office membership set. */
  @Transactional
  public Activation activateImported(
      StaffPrincipal principal,
      Long propertyId,
      JsonNode row,
      boolean confirm,
      Set<String> selectedAddresses) {
    return activate(principal, propertyId, row, confirm, true, true, selectedAddresses);
  }

  @Transactional
  public Activation undoImportedActivation(
      StaffPrincipal principal, Property property, List<String> filled, String previousAddress) {
    PropertyAttributes before = property.attributes();
    Map<String, Object> cleared = new HashMap<>();
    filled.forEach(field -> cleared.put(field, "address".equals(field) ? previousAddress : null));
    PropertyAttributes after = PropertyInputParser.merge(before, cleared);
    property.applyAttributes(after);
    property.returnToDraft();
    Property saved = propertyRepository.saveAndFlush(property);
    recordStageChange(principal, saved, before, false);
    return new Activation("RESTORED", saved.getVersion());
  }

  private void recordStageChange(
      StaffPrincipal principal, Property saved, PropertyAttributes before, boolean active) {
    var changes = changedFields(before, saved.attributes());
    changes.compare("registrationStage", !active, active);
    edits.record(principal, "PROPERTY", saved.getId(), saved.getVersion(), changes);
  }

  @Transactional
  public Activation activateInBulk(
      StaffPrincipal principal,
      Long propertyId,
      long version,
      Long emptyManagerFill,
      boolean importing) {
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    var row = JsonNodeFactory.instance.objectNode().put("version", version);
    if (property.getManagingMembershipId() == null && emptyManagerFill != null) {
      row.put("managingMembershipId", emptyManagerFill);
    }
    return activate(principal, propertyId, row, true, false, importing, null);
  }

  private Activation activate(
      StaffPrincipal principal,
      Long propertyId,
      JsonNode row,
      boolean confirm,
      boolean notifyManager,
      boolean importing,
      Set<String> selectedAddresses) {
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
    Long current = property.getManagingMembershipId();
    if (!edits.canEditProperty(principal, propertyId, current, current == null, importing)) {
      return new Activation("MANAGER_UNAVAILABLE", version, "EDIT_NOT_ALLOWED");
    }
    var patch = JsonNodeFactory.instance.objectNode().put("registrationStage", "ACTIVE");
    boolean addressMissing = property.getAddress() == null || property.getAddress().isBlank();
    if (row.hasNonNull("address")) {
      if (!addressMissing && !property.getAddress().equals(row.get("address").asString())) {
        return new Activation("ADDRESS_ALREADY_SET", version);
      }
      if (addressMissing) {
        patch.put("address", row.get("address").asString());
        if (row.hasNonNull("duplicateOverrideReason")
            && property.getDuplicateOverrideReason() == null) {
          patch.put("duplicateOverrideReason", row.get("duplicateOverrideReason").asString());
        }
      }
    }
    Long requested =
        row.hasNonNull("managingMembershipId") ? row.get("managingMembershipId").longValue() : null;
    if (current != null && requested != null && !current.equals(requested)) {
      return new Activation("MANAGER_ALREADY_SET", version);
    }
    if (current == null) {
      Long manager = requested == null ? guard.defaultManager(principal) : requested;
      if (manager == null) {
        return new Activation("MANAGER_UNAVAILABLE", version);
      }
      patch.put("managingMembershipId", manager);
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
    if (guard.isUnclassified(property)) {
      return new Activation("CATEGORY_REQUIRED", version);
    }
    if (patch.has("address")) {
      boolean repeated =
          selectedAddresses != null && !selectedAddresses.add(addressKey(attributes));
      if (attributes.duplicateOverrideReason() == null
          && (repeated || duplicated(officeId, attributes, propertyId))) {
        return new Activation("INVALID_REQUEST", version, "DUPLICATE_ADDRESS");
      }
    }
    if (!confirm) {
      return new Activation("READY", version);
    }
    PropertyAttributes before = property.attributes();
    applyPatch(principal, propertyId, version, patch, notifyManager, false);
    if (notifyManager) {
      recordStageChange(principal, property, before, true);
    }
    return new Activation(
        "ACTIVATED",
        property.getVersion(),
        current == null ? attributes.managingMembershipId() : null,
        null,
        patch.propertyNames().stream().filter(field -> !"registrationStage".equals(field)).toList(),
        patch.has("address") ? before.address() : null);
  }

  private static String addressKey(PropertyAttributes attributes) {
    return PropertyReadRepository.normalize(attributes.address())
        + '\n'
        + PropertyReadRepository.normalize(attributes.addressDetail());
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
      Long officeId, PropertyAttributes attributes, Long excludePropertyId) {
    if (attributes.address() == null || attributes.duplicateOverrideReason() != null) {
      return;
    }
    if (duplicated(officeId, attributes, excludePropertyId)) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "duplicateOverrideReason",
                  FieldErrorCode.REQUIRED,
                  "같은 주소의 매물이 있어 별도 등록 사유가 필요합니다.")));
    }
  }

  private boolean duplicated(Long officeId, PropertyAttributes attributes, Long excludePropertyId) {
    return !readRepository
        .findDuplicates(
            officeId, attributes.address(), attributes.addressDetail(), excludePropertyId, true)
        .isEmpty();
  }
}
