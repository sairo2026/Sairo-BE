package com.sairo.be.domain.task.service;

import com.sairo.be.domain.customer.dto.response.CustomerCreateResponse;
import com.sairo.be.domain.customer.entity.ProcessingBasis;
import com.sairo.be.domain.customer.service.CustomerCommandService;
import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.CustomerDefaults;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.PendingItem;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.PendingList;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.QuickCustomer;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.QuickProperty;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.SamePhoneCustomer;
import com.sairo.be.domain.task.repository.QuickRecordRepository;
import com.sairo.be.domain.task.repository.QuickRecordRepository.CustomerRef;
import com.sairo.be.domain.task.repository.QuickRecordRepository.DefaultsRow;
import com.sairo.be.domain.task.repository.QuickRecordRepository.PendingRow;
import com.sairo.be.domain.task.repository.QuickRecordRepository.SavedCustomer;
import com.sairo.be.domain.task.repository.QuickRecordRepository.SavedProperty;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class QuickRecordService {

  static final String UNKNOWN_NAME = "이름 미확인";
  static final Duration PENDING_WINDOW = Duration.ofDays(90);
  static final int SAME_PHONE_LIMIT = 5;
  static final int SAME_PHONE_SCAN = 100;
  static final int RETENTION_MONTHS_MAX = 120;
  private static final Set<String> DEFAULT_KEYS =
      Set.of("dataSource", "processingBasis", "dataPurpose", "retentionMonths");
  private static final Set<String> CUSTOMER_KEYS =
      Set.of(
          "name",
          "phone",
          "memo",
          "dataSource",
          "processingBasis",
          "dataPurpose",
          "retentionUntil");
  private static final Set<String> PROPERTY_KEYS = Set.of("name", "categoryId", "memo");

  private final QuickRecordRepository repository;
  private final WorkRepository workRepository;
  private final CustomerCommandService customerCommands;
  private final PropertyCommandService propertyCommands;
  private final IdempotentRequests idempotentRequests;
  private final OfficeMembershipLock officeLock;
  private final MemberDisplayNames displayNames;
  private final RecordScope recordScope;
  private final Clock clock;
  private final boolean enabled;
  private final boolean unclassifiedPropertyEnabled;

  public QuickRecordService(
      QuickRecordRepository repository,
      WorkRepository workRepository,
      CustomerCommandService customerCommands,
      PropertyCommandService propertyCommands,
      IdempotentRequests idempotentRequests,
      OfficeMembershipLock officeLock,
      MemberDisplayNames displayNames,
      RecordScope recordScope,
      Clock clock,
      @Value("${sairo.quick-record.enabled:false}") boolean enabled,
      @Value("${sairo.quick-record.unclassified-property-enabled:false}")
          boolean unclassifiedPropertyEnabled) {
    this.repository = repository;
    this.workRepository = workRepository;
    this.customerCommands = customerCommands;
    this.propertyCommands = propertyCommands;
    this.idempotentRequests = idempotentRequests;
    this.officeLock = officeLock;
    this.displayNames = displayNames;
    this.recordScope = recordScope;
    this.clock = clock;
    this.enabled = enabled;
    this.unclassifiedPropertyEnabled = unclassifiedPropertyEnabled;
  }

  private void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  @Transactional(readOnly = true)
  public CustomerDefaults customerDefaults(StaffPrincipal principal) {
    return repository
        .defaults(principal.officeId())
        .map(QuickRecordService::defaults)
        .orElseGet(() -> new CustomerDefaults(false, null, null, null, null, null, null));
  }

  @Transactional
  public CustomerDefaults changeCustomerDefaults(
      StaffPrincipal principal, Long expectedVersion, JsonNode body) {
    requireEnabled();
    CustomerInput.requireObject(body, DEFAULT_KEYS);
    String source = CustomerInput.requiredText(body, "dataSource", 100, true);
    ProcessingBasis basis =
        CustomerInput.requiredEnum(body, "processingBasis", ProcessingBasis.class);
    if (basis == ProcessingBasis.UNSPECIFIED) {
      throw CustomerInput.invalid(
          "processingBasis", FieldErrorCode.NOT_ALLOWED, "UNSPECIFIED는 새로 지정할 수 없습니다.");
    }
    String purpose = CustomerInput.requiredText(body, "dataPurpose", 200, true);
    Long months = CustomerInput.requiredLong(body, "retentionMonths");
    if (months < 1 || months > RETENTION_MONTHS_MAX) {
      throw CustomerInput.invalid(
          "retentionMonths",
          FieldErrorCode.OUT_OF_RANGE,
          "1개월 이상 " + RETENTION_MONTHS_MAX + "개월 이하여야 합니다.");
    }
    long officeId = principal.officeId();
    officeLock.lockShared(officeId);
    workRepository
        .member(officeId, principal.membershipId())
        .filter(member -> member.approved() && "OWNER".equals(member.role()))
        .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
    Instant now = clock.instant();
    DefaultsRow values = new DefaultsRow(source, basis.name(), purpose, months.intValue(), now, 1);
    boolean saved =
        expectedVersion == null
            ? repository.insertDefaults(officeId, values, principal.membershipId(), now)
            : repository.updateDefaults(
                officeId, values, expectedVersion, principal.membershipId(), now);
    DefaultsRow current =
        repository
            .defaults(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!saved) {
      throw BusinessException.versionConflict(current.version());
    }
    return defaults(current);
  }

  @Transactional
  public QuickCustomer createCustomer(
      StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    requireEnabled();
    CustomerInput.requireObject(body, CUSTOMER_KEYS);
    recordScope.countDuplicateCheck(principal);
    return customer(
        principal,
        idempotentRequests.execute(
            principal,
            "POST /api/quick-records/customers",
            idempotencyKey,
            body,
            Long.class,
            () -> createCustomerRow(principal, body)));
  }

  private Long createCustomerRow(StaffPrincipal principal, JsonNode body) {
    String name = CustomerInput.optionalText(body, "name", InputRules.NAME_MAX, true);
    String phone = CustomerInput.optionalText(body, "phone", 30, false);
    if (name == null && phone == null) {
      throw CustomerInput.invalid("name", FieldErrorCode.REQUIRED, "이름이나 연락처 중 하나는 입력해 주세요.");
    }
    ObjectNode create = JsonNodeFactory.instance.objectNode();
    create.put("isCorporation", false);
    create.put("name", name == null ? UNKNOWN_NAME : name);
    create.put("managingMembershipId", principal.membershipId());
    if (phone != null) {
      create.put("phone", phone);
    }
    if (!CustomerInput.isNull(body, "memo")) {
      create.set("memo", body.get("memo"));
    }
    fillCollection(principal.officeId(), body, create);
    CustomerCreateResponse created = customerCommands.create(principal, create, null);
    repository.insert(
        principal.officeId(),
        created.customerId(),
        null,
        principal.membershipId(),
        clock.instant());
    return created.customerId();
  }

  private QuickCustomer customer(StaffPrincipal principal, long customerId) {
    requireVisible(principal, Target.CUSTOMER, customerId);
    SavedCustomer saved =
        repository
            .customer(principal.officeId(), customerId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    boolean narrowed = recordScope.member(principal) != null;
    String digits = saved.phone() == null ? "" : saved.phone().replaceAll("\\D", "");
    int limit = (narrowed ? SAME_PHONE_SCAN : SAME_PHONE_LIMIT) + 1;
    List<CustomerRef> matched =
        digits.isEmpty()
            ? List.of()
            : repository.samePhone(principal.officeId(), digits, customerId, limit);
    Set<Long> visible =
        recordScope.visible(
            principal, Target.CUSTOMER, matched.stream().map(CustomerRef::customerId).toList());
    List<SamePhoneCustomer> samePhone =
        matched.stream()
            .filter(row -> visible.contains(row.customerId()))
            .limit(SAME_PHONE_LIMIT)
            .map(row -> new SamePhoneCustomer(row.customerId(), row.name()))
            .toList();
    Boolean overlap = narrowed ? visible.size() < matched.size() : null;
    return new QuickCustomer(
        customerId,
        saved.version(),
        saved.name(),
        saved.phone(),
        TimeRules.toDisplayOffset(saved.createdAt()),
        saved.dataSource(),
        saved.processingBasis(),
        saved.dataPurpose(),
        saved.retentionUntil(),
        samePhone,
        visible.size() > SAME_PHONE_LIMIT || (narrowed && matched.size() == limit),
        overlap,
        Boolean.TRUE.equals(overlap) ? RecordScope.OVERLAP_MESSAGE : null);
  }

  private void requireVisible(StaffPrincipal principal, Target target, long id) {
    if (!recordScope.visible(principal, target, List.of(id)).contains(id)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private void fillCollection(long officeId, JsonNode body, ObjectNode create) {
    DefaultsRow defaults = repository.defaults(officeId).orElse(null);
    List<FieldErrorItem> missing = new ArrayList<>();
    for (String key : List.of("dataSource", "processingBasis", "dataPurpose", "retentionUntil")) {
      if (!CustomerInput.isNull(body, key)) {
        create.set(key, body.get(key));
      } else if (defaults == null) {
        missing.add(new FieldErrorItem(key, FieldErrorCode.REQUIRED, "필수 입력입니다."));
      } else {
        create.put(key, defaultValue(defaults, key));
      }
    }
    if (!missing.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, missing);
    }
  }

  private String defaultValue(DefaultsRow defaults, String key) {
    return switch (key) {
      case "dataSource" -> defaults.dataSource();
      case "processingBasis" -> defaults.processingBasis();
      case "dataPurpose" -> defaults.dataPurpose();
      default ->
          TimeRules.displayDate(clock.instant()).plusMonths(defaults.retentionMonths()).toString();
    };
  }

  @Transactional
  public QuickProperty createProperty(
      StaffPrincipal principal, String idempotencyKey, JsonNode body) {
    requireEnabled();
    CustomerInput.requireObject(body, PROPERTY_KEYS);
    if (!unclassifiedPropertyEnabled && CustomerInput.isNull(body, "categoryId")) {
      throw CustomerInput.invalid("categoryId", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    return property(
        principal,
        idempotentRequests.execute(
            principal,
            "POST /api/quick-records/properties",
            idempotencyKey,
            body,
            Long.class,
            () -> createPropertyRow(principal, body)));
  }

  private Long createPropertyRow(StaffPrincipal principal, JsonNode body) {
    String name = CustomerInput.requiredText(body, "name", InputRules.NAME_MAX, false);
    Long categoryId = CustomerInput.optionalLong(body, "categoryId");
    String memo = CustomerInput.optionalText(body, "memo", InputRules.BODY_MEMO_MAX, false);
    Long propertyId = propertyCommands.createQuick(principal, name, categoryId, memo).propertyId();
    repository.insert(
        principal.officeId(), null, propertyId, principal.membershipId(), clock.instant());
    return propertyId;
  }

  private QuickProperty property(StaffPrincipal principal, long propertyId) {
    requireVisible(principal, Target.PROPERTY, propertyId);
    SavedProperty saved =
        repository
            .property(principal.officeId(), propertyId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return new QuickProperty(
        propertyId,
        saved.version(),
        saved.name(),
        saved.categoryId(),
        saved.unclassified(),
        saved.registrationStage(),
        TimeRules.toDisplayOffset(saved.createdAt()));
  }

  @Transactional(readOnly = true)
  public PendingList pending(StaffPrincipal principal, boolean mine, String cursor, int size) {
    List<PendingRow> rows =
        repository.pending(
            principal.officeId(),
            mine ? principal.membershipId() : null,
            clock.instant().minus(PENDING_WINDOW),
            WorkInput.idCursor(cursor),
            size + 1,
            recordScope.member(principal));
    boolean hasNext = rows.size() > size;
    List<PendingRow> shown = hasNext ? rows.subList(0, size) : rows;
    Map<Long, String> names =
        displayNames.names(
            principal.officeId(),
            shown.stream().map(PendingRow::createdBy).collect(Collectors.toSet()));
    List<PendingItem> items =
        shown.stream()
            .map(
                row ->
                    new PendingItem(
                        row.id(),
                        row.customerId() != null ? "CUSTOMER" : "PROPERTY",
                        row.customerId() != null ? row.customerId() : row.propertyId(),
                        row.name(),
                        missing(row),
                        row.createdBy(),
                        names.get(row.createdBy()),
                        TimeRules.toDisplayOffset(row.createdAt())))
            .toList();
    return new PendingList(
        items, hasNext ? Long.toString(shown.get(shown.size() - 1).id()) : null, hasNext);
  }

  private static List<String> missing(PendingRow row) {
    List<String> missing = new ArrayList<>();
    if (row.customerId() != null) {
      if (UNKNOWN_NAME.equals(row.name())) {
        missing.add("NAME");
      }
      if (row.phoneMissing()) {
        missing.add("PHONE");
      }
      return missing;
    }
    if (row.unclassified()) {
      missing.add("CATEGORY");
    }
    if (row.addressMissing()) {
      missing.add("ADDRESS");
    }
    missing.add("ACTIVATION");
    return missing;
  }

  @Transactional
  public void complete(StaffPrincipal principal, Long quickRecordId) {
    if (!repository.complete(
        principal.officeId(), quickRecordId, principal.membershipId(), clock.instant())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private static CustomerDefaults defaults(DefaultsRow row) {
    return new CustomerDefaults(
        true,
        row.dataSource(),
        row.processingBasis(),
        row.dataPurpose(),
        row.retentionMonths(),
        TimeRules.toDisplayOffset(row.updatedAt()),
        row.version());
  }
}
