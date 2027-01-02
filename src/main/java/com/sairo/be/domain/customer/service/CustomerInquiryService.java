package com.sairo.be.domain.customer.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.ContactHours;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.ContactWindow;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.Inquiries;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.Inquiry;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.InquiryHistory;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.MergedContactHours;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.StatusChange;
import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.repository.CustomerInquiryRepository;
import com.sairo.be.domain.customer.repository.CustomerInquiryRepository.Cursor;
import com.sairo.be.domain.customer.repository.CustomerInquiryRepository.EventRow;
import com.sairo.be.domain.customer.repository.CustomerInquiryRepository.HoursRow;
import com.sairo.be.domain.customer.repository.CustomerInquiryRepository.InquiryRow;
import com.sairo.be.domain.customer.repository.CustomerInquiryRepository.Values;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class CustomerInquiryService {

  enum Role {
    DEMAND,
    OWNER,
    OCCUPANT
  }

  enum Status {
    INQUIRY,
    CONTACTED,
    RECOMMENDED,
    VISITED,
    CONTRACTED,
    ON_HOLD,
    FAILED
  }

  enum VisitMethod {
    CONTACT_FIRST,
    OCCUPANT_PRESENT,
    STAFF_ACCOMPANIED,
    ANYTIME
  }

  static final int MAX_INQUIRIES = 100;
  private static final int MAX_EVENTS = 50;
  private static final int MAX_WINDOWS = 14;
  private static final int MAX_MERGED_HOURS = 20;
  private static final int TITLE_MAX = 100;
  private static final int STATUS_NOTE_MAX = 200;
  private static final int HOURS_NOTE_MAX = 100;
  private static final List<String> DAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
  private static final Pattern CURSOR = Pattern.compile("\\d{1,17}\\.\\d{1,18}");
  private static final Pattern TIME = Pattern.compile("(?:[01]\\d|2[0-3]):[0-5]\\d|24:00");
  private static final Set<String> UPDATE_KEYS =
      Set.of("title", "demandConditionId", "propertyId", "status", "statusNote", "visitMethod");
  private static final Set<String> CREATE_KEYS =
      Set.of(
          "role",
          "title",
          "demandConditionId",
          "propertyId",
          "status",
          "statusNote",
          "visitMethod");

  private final CustomerInquiryRepository repository;
  private final CustomerReadRepository readRepository;
  private final CustomerGuard guard;
  private final OfficeConsentRestriction consentRestriction;
  private final IdempotentRequests idempotentRequests;
  private final MemberDisplayNames displayNames;
  private final ObjectMapper objectMapper;
  private final Clock clock;
  private final boolean enabled;

  public CustomerInquiryService(
      CustomerInquiryRepository repository,
      CustomerReadRepository readRepository,
      CustomerGuard guard,
      OfficeConsentRestriction consentRestriction,
      IdempotentRequests idempotentRequests,
      MemberDisplayNames displayNames,
      ObjectMapper objectMapper,
      Clock clock,
      @Value("${sairo.customer.inquiry-enabled:false}") boolean enabled) {
    this.repository = repository;
    this.readRepository = readRepository;
    this.guard = guard;
    this.consentRestriction = consentRestriction;
    this.idempotentRequests = idempotentRequests;
    this.displayNames = displayNames;
    this.objectMapper = objectMapper;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public Inquiries list(StaffPrincipal principal, Long customerId, String cursor) {
    requireEnabled();
    Cursor after = decode(cursor);
    long officeId = principal.officeId();
    long finalId = finalId(officeId, customerId);
    List<InquiryRow> rows =
        repository.list(
            officeId, readRepository.mergedSet(officeId, finalId), after, MAX_INQUIRIES + 1);
    boolean hasMore = rows.size() > MAX_INQUIRIES;
    List<InquiryRow> shown = hasMore ? rows.subList(0, MAX_INQUIRIES) : rows;
    return new Inquiries(
        finalId,
        shown.stream().map(CustomerInquiryService::response).toList(),
        hasMore,
        hasMore ? encode(shown.getLast()) : null);
  }

  private static String encode(InquiryRow row) {
    return ChronoUnit.MICROS.between(Instant.EPOCH, row.updatedAt()) + "." + row.id();
  }

  private static Cursor decode(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    if (!CURSOR.matcher(raw).matches()) {
      throw CustomerInput.invalid("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.");
    }
    int split = raw.indexOf('.');
    return new Cursor(
        Instant.EPOCH.plus(Long.parseLong(raw.substring(0, split)), ChronoUnit.MICROS),
        Long.parseLong(raw.substring(split + 1)));
  }

  @Transactional
  public Inquiry create(
      StaffPrincipal principal, Long customerId, String idempotencyKey, JsonNode body) {
    requireEnabled();
    CustomerInput.requireIdempotencyKey(idempotencyKey);
    CustomerInput.requireObject(body, CREATE_KEYS);
    Role role = CustomerInput.requiredEnum(body, "role", Role.class);
    Values values = values(body, new Values(null, null, null, Status.INQUIRY.name(), null, null));
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    Long inquiryId =
        idempotentRequests.execute(
            principal,
            "POST /api/customers/" + customerId + "/inquiries",
            idempotencyKey,
            body,
            Long.class,
            () -> doCreate(principal, customerId, role, values));
    long finalId = finalId(principal.officeId(), customerId);
    return response(
        inquiry(principal, readRepository.mergedSet(principal.officeId(), finalId), inquiryId));
  }

  private void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private Long doCreate(StaffPrincipal principal, Long customerId, Role role, Values values) {
    long officeId = principal.officeId();
    Customer customer = lockActive(principal, customerId);
    List<Long> members = readRepository.mergedSet(officeId, customer.getId());
    requireReferences(officeId, members, role.name(), values, null);
    if (repository.count(officeId, members) >= MAX_INQUIRIES) {
      throw CustomerInput.invalid(
          "inquiries",
          FieldErrorCode.OUT_OF_RANGE,
          "문의는 고객 한 명당 " + MAX_INQUIRIES + "건까지 만들 수 있습니다.");
    }
    return repository.insert(
        officeId, customer.getId(), role.name(), values, principal.membershipId(), clock.instant());
  }

  @Transactional
  public Inquiry update(
      StaffPrincipal principal,
      Long customerId,
      Long inquiryId,
      long expectedVersion,
      JsonNode body) {
    requireEnabled();
    CustomerInput.requireObject(body, UPDATE_KEYS);
    if (body.isEmpty()) {
      throw CustomerInput.invalid("body", FieldErrorCode.REQUIRED, "변경할 필드를 하나 이상 보내야 합니다.");
    }
    if (!CustomerInput.isNull(body, "title") || !CustomerInput.isNull(body, "statusNote")) {
      consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    }
    Customer customer = lockActive(principal, customerId);
    List<Long> members = readRepository.mergedSet(principal.officeId(), customer.getId());
    InquiryRow current = inquiry(principal, members, inquiryId);
    if (current.version() != expectedVersion) {
      throw BusinessException.versionConflict(current.version());
    }
    Values values = values(body, current.values());
    requireReferences(principal.officeId(), members, current.role(), values, current.values());
    boolean updated =
        repository.update(
            inquiryId, values, expectedVersion, principal.membershipId(), clock.instant());
    InquiryRow saved = inquiry(principal, members, inquiryId);
    if (!updated) {
      throw BusinessException.versionConflict(saved.version());
    }
    return response(saved);
  }

  @Transactional(readOnly = true)
  public InquiryHistory history(StaffPrincipal principal, Long customerId, Long inquiryId) {
    requireEnabled();
    long officeId = principal.officeId();
    long finalId = finalId(officeId, customerId);
    inquiry(principal, readRepository.mergedSet(officeId, finalId), inquiryId);
    List<EventRow> found = repository.events(inquiryId, MAX_EVENTS + 1);
    boolean hasMore = found.size() > MAX_EVENTS;
    List<EventRow> events = hasMore ? found.subList(0, MAX_EVENTS) : found;
    Map<Long, String> names =
        displayNames.names(officeId, events.stream().map(EventRow::actor).toList());
    return new InquiryHistory(
        events.stream()
            .map(
                event ->
                    new StatusChange(
                        event.from(),
                        event.to(),
                        event.actor(),
                        names.get(event.actor()),
                        TimeRules.toDisplayOffset(event.at())))
            .toList(),
        hasMore);
  }

  @Transactional(readOnly = true)
  public ContactHours contactHours(StaffPrincipal principal, Long customerId) {
    requireEnabled();
    return hours(principal.officeId(), finalId(principal.officeId(), customerId));
  }

  @Transactional
  public ContactHours saveContactHours(
      StaffPrincipal principal, Long customerId, Long expectedVersion, JsonNode body) {
    requireEnabled();
    CustomerInput.requireObject(body, Set.of("windows", "note"));
    List<ContactWindow> windows = windows(body);
    String note = CustomerInput.optionalText(body, "note", HOURS_NOTE_MAX, true);
    long officeId = principal.officeId();
    consentRestriction.requireWriteAllowed(officeId, CUSTOMER_DATA_SAVE);
    Customer customer = lockActive(principal, customerId);
    long current =
        repository.hours(officeId, List.of(customer.getId()), 1).stream()
            .mapToLong(HoursRow::version)
            .sum();
    if (current != (expectedVersion == null ? 0L : expectedVersion)) {
      throw BusinessException.versionConflict(current);
    }
    repository.saveHours(
        officeId,
        customer.getId(),
        objectMapper.writeValueAsString(windows),
        note,
        clock.instant());
    return hours(officeId, customer.getId());
  }

  private ContactHours hours(long officeId, Long customerId) {
    HoursRow own =
        repository.hours(officeId, List.of(customerId), 1).stream().findFirst().orElse(null);
    List<Long> merged = new ArrayList<>(readRepository.mergedSet(officeId, customerId));
    merged.remove(customerId);
    List<HoursRow> history =
        merged.isEmpty() ? List.of() : repository.hours(officeId, merged, MAX_MERGED_HOURS + 2);
    HoursRow shown = own != null || history.isEmpty() ? own : history.getFirst();
    List<HoursRow> rest = history.stream().filter(row -> row != shown).toList();
    boolean hasMore = rest.size() > MAX_MERGED_HOURS;
    List<MergedContactHours> others =
        rest.stream()
            .limit(MAX_MERGED_HOURS)
            .map(
                row ->
                    new MergedContactHours(
                        row.customerId(),
                        windowsOf(row),
                        row.note(),
                        TimeRules.toDisplayOffset(row.updatedAt())))
            .toList();
    if (shown == null) {
      return new ContactHours(customerId, List.of(), null, null, 0, null, others, hasMore);
    }
    return new ContactHours(
        customerId,
        windowsOf(shown),
        shown.note(),
        TimeRules.toDisplayOffset(shown.updatedAt()),
        own == null ? 0 : own.version(),
        own == null ? shown.customerId() : null,
        others,
        hasMore);
  }

  private List<ContactWindow> windowsOf(HoursRow row) {
    return List.of(objectMapper.readValue(row.windows(), ContactWindow[].class));
  }

  private long finalId(long officeId, Long customerId) {
    guard.find(officeId, customerId);
    return readRepository.finalCustomerId(officeId, customerId);
  }

  private Customer lockActive(StaffPrincipal principal, Long customerId) {
    Customer customer = guard.lockFinal(principal.officeId(), customerId);
    guard.requireNotArchived(customer);
    return customer;
  }

  private InquiryRow inquiry(StaffPrincipal principal, List<Long> members, Long inquiryId) {
    return repository
        .find(principal.officeId(), inquiryId)
        .filter(row -> members.contains(row.customerId()))
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private void requireReferences(
      long officeId, List<Long> members, String role, Values values, Values previous) {
    Long condition = values.demandConditionId();
    if (condition != null && !Role.DEMAND.name().equals(role)) {
      throw CustomerInput.invalid(
          "demandConditionId", FieldErrorCode.NOT_ALLOWED, "희망 조건은 DEMAND 문의에서만 고를 수 있습니다.");
    }
    if (condition != null && !repository.ownsCondition(members, condition)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    Long property = values.propertyId();
    if (property == null || (previous != null && property.equals(previous.propertyId()))) {
      return;
    }
    if (!repository.isActiveProperty(officeId, property)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private static Values values(JsonNode body, Values base) {
    return new Values(
        CustomerInput.has(body, "title")
            ? CustomerInput.optionalText(body, "title", TITLE_MAX, true)
            : base.title(),
        CustomerInput.has(body, "demandConditionId")
            ? CustomerInput.optionalLong(body, "demandConditionId")
            : base.demandConditionId(),
        CustomerInput.has(body, "propertyId")
            ? CustomerInput.optionalLong(body, "propertyId")
            : base.propertyId(),
        CustomerInput.has(body, "status")
            ? CustomerInput.requiredEnum(body, "status", Status.class).name()
            : base.status(),
        CustomerInput.has(body, "statusNote")
            ? CustomerInput.optionalText(body, "statusNote", STATUS_NOTE_MAX, true)
            : base.statusNote(),
        CustomerInput.has(body, "visitMethod") ? visitMethod(body) : base.visitMethod());
  }

  private static String visitMethod(JsonNode body) {
    return CustomerInput.isNull(body, "visitMethod")
        ? null
        : CustomerInput.enumValue(body, "visitMethod", VisitMethod.class).name();
  }

  private static List<ContactWindow> windows(JsonNode body) {
    JsonNode node = body.get("windows");
    if (node == null || !node.isArray()) {
      throw CustomerInput.invalid("windows", FieldErrorCode.TYPE_MISMATCH, "배열이어야 합니다.");
    }
    if (node.size() > MAX_WINDOWS) {
      throw CustomerInput.invalid(
          "windows", FieldErrorCode.OUT_OF_RANGE, "시간대는 " + MAX_WINDOWS + "개까지입니다.");
    }
    List<ContactWindow> windows = new ArrayList<>();
    for (JsonNode item : node) {
      CustomerInput.requireObject(item, Set.of("day", "from", "to"));
      String day = CustomerInput.requiredText(item, "day", 3, false);
      String from = CustomerInput.requiredText(item, "from", 5, false);
      String to = CustomerInput.requiredText(item, "to", 5, false);
      if (!DAYS.contains(day) || !TIME.matcher(from).matches() || !TIME.matcher(to).matches()) {
        throw CustomerInput.invalid(
            "windows", FieldErrorCode.INVALID_FORMAT, "요일은 MON~SUN, 시각은 HH:mm이어야 합니다.");
      }
      if (from.compareTo(to) >= 0) {
        throw CustomerInput.invalid(
            "windows", FieldErrorCode.OUT_OF_RANGE, "끝나는 시각은 시작 시각보다 늦어야 합니다.");
      }
      windows.add(new ContactWindow(day, from, to));
    }
    return windows;
  }

  private static Inquiry response(InquiryRow row) {
    return new Inquiry(
        row.id(),
        row.role(),
        row.values().title(),
        row.values().demandConditionId(),
        row.dealType(),
        row.values().propertyId(),
        row.propertyName(),
        row.values().status(),
        row.values().statusNote(),
        row.values().visitMethod(),
        TimeRules.toDisplayOffset(row.statusChangedAt()),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.updatedAt()),
        row.version());
  }
}
