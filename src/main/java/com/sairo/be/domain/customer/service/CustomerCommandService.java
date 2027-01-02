package com.sairo.be.domain.customer.service;

import static com.sairo.be.domain.customer.service.CustomerInput.has;
import static com.sairo.be.domain.customer.service.CustomerInput.isNull;
import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.customer.dto.response.CustomerCreateResponse;
import com.sairo.be.domain.customer.dto.response.CustomerDetailResponse;
import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.entity.ProcessingBasis;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.CustomerRepository;
import com.sairo.be.domain.property.entity.EntityLifecycleEvent;
import com.sairo.be.domain.property.entity.LifecycleCreationSource;
import com.sairo.be.domain.property.repository.EntityLifecycleEventRepository;
import com.sairo.be.domain.property.service.WorkEditService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.DeletionOutcome;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PhoneNumbers;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class CustomerCommandService {

  private static final Set<String> CREATE_KEYS =
      Set.of(
          "isCorporation",
          "name",
          "managingMembershipId",
          "dataSource",
          "processingBasis",
          "dataPurpose",
          "retentionUntil",
          "phone",
          "secondaryPhone",
          "email",
          "memo");
  private static final Set<String> UPDATE_KEYS =
      Set.of(
          "name",
          "managingMembershipId",
          "phone",
          "secondaryPhone",
          "email",
          "memo",
          "dataSource",
          "processingBasis",
          "dataPurpose",
          "retentionUntil");
  private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
  private static final int PHONE_MAX = 30;
  private static final int EMAIL_MAX = 254;
  static final String MANAGER_MESSAGE = "고객 담당자로 지정됐습니다.";

  private final CustomerRepository customerRepository;
  private final CustomerReadRepository readRepository;
  private final EntityLifecycleEventRepository lifecycleEventRepository;
  private final CustomerGuard guard;
  private final CustomerDetailAssembler assembler;
  private final NotificationPublisher notificationPublisher;
  private final IdempotentRequests idempotentRequests;
  private final OfficeConsentRestriction consentRestriction;
  private final OfficeMembershipLock officeLock;
  private final WorkAssignmentEvents assignmentEvents;
  private final WorkEditService edits;
  private final Clock clock;
  private final boolean leadingZeroChecked;

  public CustomerCommandService(
      CustomerRepository customerRepository,
      CustomerReadRepository readRepository,
      EntityLifecycleEventRepository lifecycleEventRepository,
      CustomerGuard guard,
      CustomerDetailAssembler assembler,
      NotificationPublisher notificationPublisher,
      IdempotentRequests idempotentRequests,
      OfficeConsentRestriction consentRestriction,
      OfficeMembershipLock officeLock,
      WorkAssignmentEvents assignmentEvents,
      WorkEditService edits,
      Clock clock,
      @Value("${sairo.quick-record.enabled:false}") boolean leadingZeroChecked) {
    this.customerRepository = customerRepository;
    this.readRepository = readRepository;
    this.lifecycleEventRepository = lifecycleEventRepository;
    this.guard = guard;
    this.assembler = assembler;
    this.notificationPublisher = notificationPublisher;
    this.idempotentRequests = idempotentRequests;
    this.consentRestriction = consentRestriction;
    this.officeLock = officeLock;
    this.assignmentEvents = assignmentEvents;
    this.edits = edits;
    this.clock = clock;
    this.leadingZeroChecked = leadingZeroChecked;
  }

  @Transactional
  public CustomerCreateResponse create(
      StaffPrincipal principal, JsonNode body, String idempotencyKey) {
    return idempotentRequests.execute(
        principal,
        "POST /api/customers",
        idempotencyKey,
        body,
        CustomerCreateResponse.class,
        () -> register(principal, body, LifecycleCreationSource.MANUAL));
  }

  @Transactional
  public CustomerCreateResponse createImported(StaffPrincipal principal, JsonNode body) {
    return register(principal, body, LifecycleCreationSource.IMPORT);
  }

  private CustomerCreateResponse register(
      StaffPrincipal principal, JsonNode body, LifecycleCreationSource creationSource) {
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    CustomerInput.requireObject(body, CREATE_KEYS);
    boolean corporation = CustomerInput.requiredBoolean(body, "isCorporation");
    String name = CustomerInput.requiredText(body, "name", 100, true);
    Long managerId = CustomerInput.requiredLong(body, "managingMembershipId");
    String dataSource = CustomerInput.requiredText(body, "dataSource", 100, true);
    ProcessingBasis basis = basis(body, true);
    String purpose = CustomerInput.requiredText(body, "dataPurpose", 200, true);
    LocalDate retention = CustomerInput.requiredDate(body, "retentionUntil");
    String phone = phone(body, "phone");
    String secondary = phone(body, "secondaryPhone");
    String email = email(body);
    String memo = CustomerInput.optionalText(body, "memo", 10_000, true);
    officeLock.lockShared(principal.officeId());
    guard.validateManager(principal.officeId(), managerId, "managingMembershipId");
    Customer customer =
        Customer.register(
            principal.officeId(),
            corporation,
            name,
            managerId,
            dataSource,
            basis,
            purpose,
            retention);
    customer.changeContact(phone, secondary, email);
    customer.changeMemo(memo);
    Customer saved = customerRepository.saveAndFlush(customer);
    lifecycleEventRepository.save(
        EntityLifecycleEvent.customerCreated(
            principal.officeId(),
            saved.getId(),
            saved.getCreatedAt(),
            principal.membershipId(),
            creationSource));
    return new CustomerCreateResponse(
        saved.getId(),
        null,
        saved.getOfficeId(),
        TimeRules.toDisplayOffset(saved.getCreatedAt()),
        TimeRules.toDisplayOffset(saved.getUpdatedAt()),
        saved.getVersion(),
        saved.getProcessingBasis().name());
  }

  @Transactional
  public CustomerDetailResponse update(
      StaffPrincipal principal, Long customerId, long expectedVersion, JsonNode body) {
    CustomerInput.requireObject(body, UPDATE_KEYS);
    if (!body.propertyNames().iterator().hasNext()) {
      throw CustomerInput.invalid("body", FieldErrorCode.REQUIRED, "변경할 필드를 하나 이상 보내야 합니다.");
    }
    String name = has(body, "name") ? CustomerInput.requiredText(body, "name", 100, true) : null;
    Long managerId =
        has(body, "managingMembershipId")
            ? CustomerInput.requiredLong(body, "managingMembershipId")
            : null;
    String dataSource =
        has(body, "dataSource") ? CustomerInput.requiredText(body, "dataSource", 100, true) : null;
    ProcessingBasis basis = has(body, "processingBasis") ? basis(body, true) : null;
    String purpose =
        has(body, "dataPurpose")
            ? CustomerInput.requiredText(body, "dataPurpose", 200, true)
            : null;
    LocalDate retention =
        has(body, "retentionUntil") ? CustomerInput.requiredDate(body, "retentionUntil") : null;
    String phone = has(body, "phone") ? phoneText(body, "phone") : null;
    String secondary = has(body, "secondaryPhone") ? phoneText(body, "secondaryPhone") : null;
    String email = has(body, "email") ? email(body) : null;
    String memo = has(body, "memo") ? CustomerInput.optionalText(body, "memo", 10_000, true) : null;
    officeLock.lockShared(principal.officeId());
    Customer customer = guard.lock(principal.officeId(), customerId);
    boolean managerChanged =
        managerId != null && !managerId.equals(customer.getManagingMembershipId());
    edits.requireEditor(
        principal, "CUSTOMER", customerId, customer.getManagingMembershipId(), managerChanged);
    guard.requireNotMerged(customerId);
    guard.requireNotArchived(customer);
    guard.requireVersion(customer, expectedVersion);
    if (addsValue(customer.getPhone(), phone)
        || addsValue(customer.getSecondaryPhone(), secondary)
        || addsValue(customer.getEmail(), email)
        || addsValue(customer.getMemo(), memo)) {
      consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    }
    if (!Objects.equals(phone, customer.getPhone())) {
      requireContactFormat("phone", phone);
    }
    if (!Objects.equals(secondary, customer.getSecondaryPhone())) {
      requireContactFormat("secondaryPhone", secondary);
    }
    var changes = new WorkEditService.Changes();
    if (has(body, "name")) {
      changes.compare("name", customer.getName(), name);
    }
    if (has(body, "managingMembershipId")) {
      changes.compare("managingMembershipId", customer.getManagingMembershipId(), managerId);
    }
    if (has(body, "phone")) {
      changes.compare("phone", customer.getPhone(), phone);
    }
    if (has(body, "secondaryPhone")) {
      changes.compare("secondaryPhone", customer.getSecondaryPhone(), secondary);
    }
    if (has(body, "email")) {
      changes.compare("email", customer.getEmail(), email);
    }
    if (has(body, "memo")) {
      changes.compare("memo", customer.getMemo(), memo);
    }
    if (has(body, "dataSource")) {
      changes.compare("dataSource", customer.getDataSource(), dataSource);
    }
    if (has(body, "processingBasis")) {
      changes.compare("processingBasis", customer.getProcessingBasis(), basis);
    }
    if (has(body, "dataPurpose")) {
      changes.compare("dataPurpose", customer.getDataPurpose(), purpose);
    }
    if (has(body, "retentionUntil")) {
      changes.compare("retentionUntil", customer.getRetentionUntil(), retention);
    }
    if (name != null) {
      customer.changeName(name);
    }
    if (managerChanged) {
      guard.validateManager(principal.officeId(), managerId, "managingMembershipId");
      assignmentEvents.recordAssignment(
          principal.officeId(),
          "CUSTOMER",
          customerId,
          "ASSIGN",
          customer.getManagingMembershipId(),
          managerId,
          principal.membershipId(),
          clock.instant());
      customer.changeManager(managerId);
      if (!managerId.equals(principal.membershipId())) {
        notificationPublisher.publishToMembership(
            managerId,
            new Notice(
                principal.officeId(),
                null,
                "ASSIGNEE_CHANGED",
                MANAGER_MESSAGE,
                "CUSTOMER",
                customerId));
      }
    }
    if (has(body, "phone") || has(body, "secondaryPhone") || has(body, "email")) {
      customer.changeContact(
          has(body, "phone") ? phone : customer.getPhone(),
          has(body, "secondaryPhone") ? secondary : customer.getSecondaryPhone(),
          has(body, "email") ? email : customer.getEmail());
    }
    if (has(body, "memo")) {
      customer.changeMemo(memo);
    }
    customer.changeCollection(
        dataSource != null ? dataSource : customer.getDataSource(),
        basis != null ? basis : customer.getProcessingBasis(),
        purpose != null ? purpose : customer.getDataPurpose(),
        retention != null ? retention : customer.getRetentionUntil());
    Customer saved = customerRepository.saveAndFlush(customer);
    if (saved.getVersion() != expectedVersion) {
      edits.record(principal, "CUSTOMER", customerId, saved.getVersion(), changes);
    }
    return assembler.assemble(principal, saved);
  }

  private static boolean addsValue(String current, String next) {
    return next != null && !next.isBlank() && (current == null || current.isBlank());
  }

  @Transactional
  public void delete(
      StaffPrincipal principal,
      Long customerId,
      Long expectedVersion,
      DeletionOutcome expectedOutcome) {
    officeLock.lockShared(principal.officeId());
    Customer customer = guard.lock(principal.officeId(), customerId);
    edits.requireEditor(
        principal, "CUSTOMER", customerId, customer.getManagingMembershipId(), true);
    guard.requireNotMerged(customerId);
    if (expectedVersion != null) {
      guard.requireVersion(customer, expectedVersion);
    }
    guard.requireNotArchived(customer);
    DeletionOutcome outcome =
        readRepository.isDeletable(readRepository.mergedSet(principal.officeId(), customerId))
            ? DeletionOutcome.DELETE
            : DeletionOutcome.ARCHIVE;
    outcome.requireExpected(expectedOutcome);
    if (outcome == DeletionOutcome.DELETE) {
      readRepository.deleteCustomerRows(customerId);
      return;
    }
    Instant now = clock.instant();
    customer.archive(now);
    lifecycleEventRepository.save(
        EntityLifecycleEvent.customerArchived(
            principal.officeId(), customerId, now, principal.membershipId()));
    customerRepository.saveAndFlush(customer);
  }

  @Transactional
  public CustomerDetailResponse restore(
      StaffPrincipal principal, Long customerId, Long expectedVersion) {
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    officeLock.lockShared(principal.officeId());
    Customer customer = guard.lock(principal.officeId(), customerId);
    edits.requireEditor(
        principal, "CUSTOMER", customerId, customer.getManagingMembershipId(), true);
    guard.requireNotMerged(customerId);
    if (expectedVersion != null) {
      guard.requireVersion(customer, expectedVersion);
    }
    if (!customer.isArchived()) {
      throw new BusinessException(ErrorCode.CUSTOMER_NOT_ARCHIVED);
    }
    customer.restore();
    lifecycleEventRepository.save(
        EntityLifecycleEvent.customerRestored(
            principal.officeId(), customerId, clock.instant(), principal.membershipId()));
    return assembler.assemble(principal, customerRepository.saveAndFlush(customer));
  }

  private static ProcessingBasis basis(JsonNode body, boolean required) {
    if (isNull(body, "processingBasis")) {
      if (required) {
        throw CustomerInput.invalid("processingBasis", FieldErrorCode.REQUIRED, "필수 입력입니다.");
      }
      return null;
    }
    ProcessingBasis basis = CustomerInput.enumValue(body, "processingBasis", ProcessingBasis.class);
    if (basis == ProcessingBasis.UNSPECIFIED) {
      throw CustomerInput.invalid(
          "processingBasis", FieldErrorCode.NOT_ALLOWED, "UNSPECIFIED는 새로 지정할 수 없습니다.");
    }
    return basis;
  }

  private String phone(JsonNode body, String key) {
    String value = phoneText(body, key);
    requireContactFormat(key, value);
    return value;
  }

  private String phoneText(JsonNode body, String key) {
    boolean missingZero =
        leadingZeroChecked
            && !CustomerInput.isNull(body, key)
            && body.get(key).isString()
            && PhoneNumbers.isMobileWithoutLeadingZero(body.get(key).asString());
    String value = CustomerInput.optionalText(body, key, PHONE_MAX, !missingZero);
    if (value == null) {
      return null;
    }
    return PhoneNumbers.normalize(value).orElse(value);
  }

  private void requireContactFormat(String field, String value) {
    if (value != null && !PhoneNumbers.isContactNumber(value)) {
      throw CustomerInput.invalid(field, FieldErrorCode.INVALID_FORMAT, "연락처 형식이 올바르지 않습니다.");
    }
    if (leadingZeroChecked && PhoneNumbers.isMobileWithoutLeadingZero(value)) {
      throw CustomerInput.invalid(
          field, FieldErrorCode.INVALID_FORMAT, "휴대전화 번호 앞의 0이 빠진 것 같습니다. 번호를 확인해 주세요.");
    }
  }

  private static String email(JsonNode body) {
    String value = CustomerInput.optionalText(body, "email", EMAIL_MAX, true);
    if (value != null && !EMAIL.matcher(value).matches()) {
      throw CustomerInput.invalid("email", FieldErrorCode.INVALID_FORMAT, "이메일 형식이 올바르지 않습니다.");
    }
    return value;
  }
}
