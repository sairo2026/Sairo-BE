package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.domain.visit.dto.response.ContactRecordResponses.ContactRecordListResponse;
import com.sairo.be.domain.visit.dto.response.ContactRecordResponses.ContactRecordResponse;
import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.VisitContactRecordRepository;
import com.sairo.be.domain.visit.repository.VisitContactRecordRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * 긴급 방문, 예약 없는 현장 방문, 전화로 합의한 방문의 연락 기록을 남긴다. 기록은 추가만 가능하고 일정은 바꾸지 않는다. 승인자가 가능하다고 한 시간 밖으로 잡은 방문은
 * 승인자 동의 방법과 시각이 있어야만 남길 수 있다.
 */
@Profile("!migrate")
@Service
public class VisitContactRecordService {

  static final Duration PAST_LIMIT = Duration.ofDays(7);
  static final Duration FUTURE_LIMIT = Duration.ofDays(30);
  static final int MEMO_MAX = 300;
  private static final Set<String> KEYS =
      Set.of(
          "recordKind",
          "contactParty",
          "contactMethod",
          "visitStartsAt",
          "outsideApprovedTime",
          "approverConsentMethod",
          "approverConsentedAt",
          "propertyId",
          "memo");
  private static final Set<String> KINDS = Set.of("EMERGENCY", "WALK_IN", "PHONE_AGREED");
  private static final Set<String> PARTIES = Set.of("APPROVER", "CUSTOMER", "BOTH");
  private static final Set<String> METHODS = Set.of("PHONE", "IN_PERSON", "MESSAGE");
  private static final Pattern PHONE_LIKE =
      Pattern.compile("(?<!\\d)(\\+?82[-. ]?)?0?\\d{1,2}[-. ]?\\d{3,4}[-. ]?\\d{4}(?!\\d)");

  private final VisitContactRecordRepository repository;
  private final CoordinationAccess access;
  private final ManagingMemberDirectory memberDirectory;
  private final Clock clock;

  public VisitContactRecordService(
      VisitContactRecordRepository repository,
      CoordinationAccess access,
      ManagingMemberDirectory memberDirectory,
      Clock clock) {
    this.repository = repository;
    this.access = access;
    this.memberDirectory = memberDirectory;
    this.clock = clock;
  }

  @Transactional
  public ContactRecordResponse record(
      StaffPrincipal principal, Long coordinationId, JsonNode body) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    CustomerInput.requireObject(body, KEYS);
    String kind = choice(body, "recordKind", KINDS);
    String party = choice(body, "contactParty", PARTIES);
    String method = choice(body, "contactMethod", METHODS);
    Instant startsAt =
        CustomerInput.requiredDateTime(body, "visitStartsAt")
            .toInstant()
            .truncatedTo(ChronoUnit.MICROS);
    if (startsAt.isBefore(now.minus(PAST_LIMIT)) || startsAt.isAfter(now.plus(FUTURE_LIMIT))) {
      throw CustomerInput.invalid(
          "visitStartsAt", FieldErrorCode.OUT_OF_RANGE, "최근 7일 전부터 30일 이내의 방문만 기록합니다.");
    }
    Boolean outside = CustomerInput.requiredBoolean(body, "outsideApprovedTime");
    String consentMethod =
        CustomerInput.isNull(body, "approverConsentMethod")
            ? null
            : choice(body, "approverConsentMethod", METHODS);
    OffsetDateTime consentedAtValue = CustomerInput.optionalDateTime(body, "approverConsentedAt");
    Instant consentedAt =
        consentedAtValue == null
            ? null
            : consentedAtValue.toInstant().truncatedTo(ChronoUnit.MICROS);
    if ((consentMethod == null) != (consentedAt == null)) {
      throw CustomerInput.invalid(
          consentMethod == null ? "approverConsentMethod" : "approverConsentedAt",
          FieldErrorCode.REQUIRED,
          "승인자 동의 방법과 시각은 함께 입력합니다.");
    }
    if (outside && consentMethod == null) {
      throw CustomerInput.invalid(
          "approverConsentMethod",
          FieldErrorCode.REQUIRED,
          "승인자가 가능하다고 한 시간 밖의 방문은 승인자 동의가 있어야 기록할 수 있습니다.");
    }
    if (consentedAt != null && consentedAt.isAfter(now)) {
      throw CustomerInput.invalid(
          "approverConsentedAt", FieldErrorCode.OUT_OF_RANGE, "미래 시각은 입력할 수 없습니다.");
    }
    Long propertyId = CustomerInput.optionalLong(body, "propertyId");
    String memo = CustomerInput.optionalText(body, "memo", MEMO_MAX, false);
    if (memo != null && PHONE_LIKE.matcher(memo).find()) {
      throw CustomerInput.invalid(
          "memo", FieldErrorCode.INVALID_VALUE, "전화번호 같은 개인정보는 메모에 적지 않습니다.");
    }
    VisitCoordination coordination = access.view(principal, coordinationId);
    if (coordination.getStatus() == CoordinationStatus.CANCELLED
        || (coordination.getCustomerId() == null && !"APPROVER".equals(party))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (principal.role() == StaffRole.DEPUTY && (outside || consentMethod != null)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (propertyId != null
        && !repository.isCandidate(coordinationId, propertyId, principal.officeId())) {
      throw CustomerInput.invalid("propertyId", FieldErrorCode.INVALID_VALUE, "이 조율의 후보 매물이 아닙니다.");
    }
    Row saved =
        repository.insert(
            principal.officeId(),
            new Row(
                null,
                coordinationId,
                propertyId,
                kind,
                party,
                method,
                startsAt,
                outside,
                consentMethod,
                consentedAt,
                memo,
                principal.membershipId(),
                now));
    return response(saved, nameOf(principal.membershipId()));
  }

  @Transactional(readOnly = true)
  public ContactRecordListResponse list(StaffPrincipal principal, Long coordinationId) {
    access.view(principal, coordinationId);
    List<Row> rows = repository.list(principal.officeId(), coordinationId);
    Map<Long, String> names = new HashMap<>();
    return new ContactRecordListResponse(
        rows.stream()
            .map(
                row ->
                    response(
                        row, names.computeIfAbsent(row.recordedByMembershipId(), this::nameOf)))
            .toList());
  }

  private String nameOf(Long membershipId) {
    return memberDirectory
        .find(membershipId)
        .map(ManagingMemberDirectory.ManagingMember::displayName)
        .orElse(null);
  }

  private static ContactRecordResponse response(Row row, String recordedByName) {
    return new ContactRecordResponse(
        row.id(),
        row.coordinationId(),
        row.propertyId(),
        row.recordKind(),
        row.contactParty(),
        row.contactMethod(),
        TimeRules.toDisplayOffset(row.visitStartsAt()),
        row.outsideApprovedTime(),
        row.approverConsentMethod(),
        TimeRules.toDisplayOffset(row.approverConsentedAt()),
        row.memo(),
        row.recordedByMembershipId(),
        TimeRules.toDisplayOffset(row.recordedAt()),
        recordedByName);
  }

  private static String choice(JsonNode body, String key, Set<String> allowed) {
    if (CustomerInput.isNull(body, key)) {
      throw CustomerInput.invalid(key, FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    JsonNode node = body.get(key);
    if (!node.isString() || !allowed.contains(node.asString())) {
      throw CustomerInput.invalid(key, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
    return node.asString();
  }
}
