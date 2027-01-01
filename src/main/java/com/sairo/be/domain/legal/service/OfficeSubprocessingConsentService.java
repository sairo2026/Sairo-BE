package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Change;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.ConsentAccess;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Copy;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Current;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.EventItem;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Events;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.PurposeState;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Status;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository.Event;
import com.sairo.be.domain.legal.repository.OfficeSubprocessingConsentRepository.NewEvent;
import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy.Requirement;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.CoOwnerAuthority;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * 사무소 대표의 재위탁 동의·철회를 추가 전용 이력으로 남기고 현재 상태를 계산한다. 동의와 철회는 대표 계정만 할 수 있고, 같은 사무소·목적의 기록은 어드바이저리 락으로
 * 직렬화한다. 이미 같은 상태이면 새 기록을 만들지 않는다.
 */
@Profile("!migrate")
@Service
public class OfficeSubprocessingConsentService {

  static final int HISTORY_LIMIT = 200;
  private static final Set<String> RECORD_KEYS =
      Set.of("noticeVersion", "providerListVersion", "copyVersion", "purposeCodes");
  private static final Set<String> WITHDRAW_KEYS = Set.of("purposeCodes");

  private final OfficeSubprocessingConsentRepository repository;
  private final SubprocessingConsentPolicy policy;
  private final OfficeSubprocessingRestriction restriction;
  private final ManagingMemberDirectory memberDirectory;
  private final OfficeMembershipLock officeLock;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;
  private final CoOwnerAuthority coOwners;

  public OfficeSubprocessingConsentService(
      OfficeSubprocessingConsentRepository repository,
      SubprocessingConsentPolicy policy,
      OfficeSubprocessingRestriction restriction,
      ManagingMemberDirectory memberDirectory,
      OfficeMembershipLock officeLock,
      AdvisoryLock advisoryLock,
      Clock clock,
      CoOwnerAuthority coOwners) {
    this.repository = repository;
    this.policy = policy;
    this.restriction = restriction;
    this.memberDirectory = memberDirectory;
    this.officeLock = officeLock;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
    this.coOwners = coOwners;
  }

  @Transactional
  public Status status(StaffPrincipal principal) {
    requireReader(principal);
    return buildStatus(principal);
  }

  @Transactional
  public ConsentAccess access(StaffPrincipal principal) {
    requireReader(principal);
    Long officeId = principal.officeId();
    Optional<Requirement> requirement = policy.current();
    Optional<Event> latest = repository.latest(officeId, SubprocessingPurpose.SERVICE_INFRA.name());
    return new ConsentAccess(
        policy.enabled(),
        requirement.isPresent(),
        restriction.customerDataWriteBlocked(officeId, requirement, latest),
        canManage(principal));
  }

  @Transactional
  public Change record(StaffPrincipal principal, JsonNode body) {
    requireOwner(principal);
    CustomerInput.requireObject(body, RECORD_KEYS);
    String noticeVersion = CustomerInput.requiredText(body, "noticeVersion", 20, false);
    String providerListVersion = CustomerInput.requiredText(body, "providerListVersion", 20, false);
    String copyVersion = CustomerInput.requiredText(body, "copyVersion", 40, false);
    List<SubprocessingPurpose> purposes = parsePurposes(body);

    lock(principal.officeId());
    Requirement requirement =
        policy.current().orElseThrow(() -> new BusinessException(ErrorCode.FEATURE_NOT_OPEN));
    if (!requirement.matches(noticeVersion, providerListVersion)
        || !SubprocessingConsentCopy.VERSION.equals(copyVersion)) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }

    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    boolean changed = false;
    for (SubprocessingPurpose purpose : purposes) {
      Optional<Event> latest = repository.latest(principal.officeId(), purpose.name());
      if (latest.isPresent() && isEffectiveConsent(latest.get(), requirement)) {
        continue;
      }
      repository.insert(
          new NewEvent(
              principal.officeId(),
              purpose.name(),
              purpose.requirementType(),
              "CONSENT",
              requirement.notice().version(),
              requirement.providerList().version(),
              requirement.notice().sha256(),
              requirement.providerList().sha256(),
              SubprocessingConsentCopy.VERSION,
              SubprocessingConsentCopy.labelSha256(purpose),
              principal.userId(),
              principal.membershipId(),
              recordedRole(principal),
              now));
      changed = true;
    }
    if (purposes.contains(SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION)
        && !isEffectiveConsent(
            repository.latest(principal.officeId(), SubprocessingPurpose.SERVICE_INFRA.name()),
            requirement)) {
      throw CustomerInput.invalid(
          "purposeCodes", FieldErrorCode.INVALID_VALUE, "선택 항목은 필수 항목에 동의한 뒤에만 동의할 수 있습니다.");
    }
    return new Change(changed, buildStatus(principal));
  }

  @Transactional
  public Change withdraw(StaffPrincipal principal, JsonNode body) {
    requireOwner(principal);
    CustomerInput.requireObject(body, WITHDRAW_KEYS);
    List<SubprocessingPurpose> purposes = parsePurposes(body);

    lock(principal.officeId());
    if (purposes.contains(SubprocessingPurpose.SERVICE_INFRA)
        && !purposes.contains(SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION)) {
      purposes.add(SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION);
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    boolean changed = false;
    for (SubprocessingPurpose purpose : purposes) {
      Optional<Event> latest = repository.latest(principal.officeId(), purpose.name());
      if (latest.isEmpty() || !"CONSENT".equals(latest.get().eventType())) {
        continue;
      }
      Event consent = latest.get();
      repository.insert(
          new NewEvent(
              principal.officeId(),
              purpose.name(),
              purpose.requirementType(),
              "WITHDRAWAL",
              consent.noticeVersion(),
              consent.providerListVersion(),
              consent.noticeSha256(),
              consent.providerListSha256(),
              consent.copyVersion(),
              consent.copySha256(),
              principal.userId(),
              principal.membershipId(),
              recordedRole(principal),
              now));
      changed = true;
    }
    return new Change(changed, buildStatus(principal));
  }

  @Transactional
  public Events events(StaffPrincipal principal) {
    requireOwner(principal);
    Map<Long, Optional<String>> names = new HashMap<>();
    List<EventItem> items =
        repository.history(principal.officeId(), HISTORY_LIMIT).stream()
            .map(
                event ->
                    new EventItem(
                        event.id(),
                        event.purposeCode(),
                        event.requirementType(),
                        event.eventType(),
                        event.noticeVersion(),
                        event.providerListVersion(),
                        event.copyVersion(),
                        names
                            .computeIfAbsent(
                                event.recordedByMembershipId(),
                                id -> nameOf(principal.officeId(), id))
                            .orElse(null),
                        TimeRules.toDisplayOffset(event.recordedAt())))
            .toList();
    return new Events(items);
  }

  static boolean isEffectiveConsent(Optional<Event> latest, Requirement requirement) {
    return latest.isPresent() && isEffectiveConsent(latest.get(), requirement);
  }

  static boolean isEffectiveConsent(Event latest, Requirement requirement) {
    return "CONSENT".equals(latest.eventType())
        && SubprocessingConsentCopy.VERSION.equals(latest.copyVersion())
        && requirement.matches(latest.noticeVersion(), latest.providerListVersion())
        && requirement.notice().sha256().equals(latest.noticeSha256())
        && requirement.providerList().sha256().equals(latest.providerListSha256())
        && SubprocessingConsentCopy.labelSha256(SubprocessingPurpose.valueOf(latest.purposeCode()))
            .equals(latest.copySha256());
  }

  private Status buildStatus(StaffPrincipal principal) {
    boolean owner = canManage(principal);
    Optional<Requirement> requirement = policy.current();
    Map<SubprocessingPurpose, Optional<Event>> latest = new EnumMap<>(SubprocessingPurpose.class);
    for (SubprocessingPurpose purpose : SubprocessingPurpose.values()) {
      latest.put(purpose, repository.latest(principal.officeId(), purpose.name()));
    }
    boolean usable = policy.enabled() && requirement.isPresent();
    boolean requiredEffective =
        usable
            && isEffectiveConsent(
                latest.get(SubprocessingPurpose.SERVICE_INFRA), requirement.get());
    List<PurposeState> purposes = new ArrayList<>();
    for (SubprocessingPurpose purpose : SubprocessingPurpose.values()) {
      Optional<Event> event = latest.get(purpose);
      String state = stateOf(event, requirement);
      boolean effective =
          usable
              && "CONSENTED".equals(state)
              && (purpose == SubprocessingPurpose.SERVICE_INFRA || requiredEffective);
      purposes.add(
          new PurposeState(
              purpose.name(),
              purpose.requirementType(),
              SubprocessingConsentCopy.label(purpose),
              state,
              effective,
              event.map(Event::noticeVersion).orElse(null),
              event.map(Event::providerListVersion).orElse(null),
              event.map(e -> TimeRules.toDisplayOffset(e.recordedAt())).orElse(null),
              owner
                  ? event
                      .flatMap(e -> nameOf(principal.officeId(), e.recordedByMembershipId()))
                      .orElse(null)
                  : null));
    }
    boolean restricted =
        restriction.customerDataWriteBlocked(
            principal.officeId(), requirement, latest.get(SubprocessingPurpose.SERVICE_INFRA));
    return new Status(
        policy.enabled(),
        requirement.isPresent(),
        policy.customerEmailGate(),
        exposedGraceEndsOn(policy.launchGuard(), policy.graceEndsOn()).orElse(null),
        graceActive(
            policy.launchGuard(), policy.graceEndsOn(), TimeRules.displayDate(clock.instant())),
        policy.postGracePolicy(),
        restricted,
        policy.effectiveOn().orElse(null),
        owner,
        requirement.map(OfficeSubprocessingConsentService::currentOf).orElse(null),
        new Copy(SubprocessingConsentCopy.VERSION, SubprocessingConsentCopy.STATUS),
        purposes,
        restricted ? OfficeConsentRestriction.ALLOWED_TASKS : List.of());
  }

  static Optional<java.time.LocalDate> exposedGraceEndsOn(
      boolean launchGuard, Optional<java.time.LocalDate> graceEndsOn) {
    return launchGuard ? Optional.empty() : graceEndsOn;
  }

  static boolean graceActive(
      boolean launchGuard, Optional<java.time.LocalDate> graceEndsOn, java.time.LocalDate today) {
    return !launchGuard && graceEndsOn.map(end -> !today.isAfter(end)).orElse(false);
  }

  public static String stateOf(Optional<Event> event, Optional<Requirement> requirement) {
    if (event.isEmpty()) {
      return "NOT_CONSENTED";
    }
    if ("WITHDRAWAL".equals(event.get().eventType())) {
      return "WITHDRAWN";
    }
    boolean stale =
        requirement.isPresent()
            ? !isEffectiveConsent(event.get(), requirement.get())
            : !SubprocessingConsentCopy.VERSION.equals(event.get().copyVersion());
    return stale ? "RECONSENT_REQUIRED" : "CONSENTED";
  }

  private static Current currentOf(Requirement requirement) {
    return new Current(
        requirement.notice().version(),
        requirement.notice().body(),
        TimeRules.toDisplayOffset(requirement.notice().effectiveAt()),
        requirement.providerList().version(),
        requirement.providerList().body(),
        TimeRules.toDisplayOffset(requirement.providerList().effectiveAt()));
  }

  private Optional<String> nameOf(Long officeId, Long membershipId) {
    return memberDirectory
        .find(membershipId)
        .filter(member -> officeId.equals(member.officeId()))
        .map(ManagingMemberDirectory.ManagingMember::displayName);
  }

  private void lock(Long officeId) {
    List<String> keys = new ArrayList<>();
    for (SubprocessingPurpose purpose : SubprocessingPurpose.values()) {
      keys.add(consentLockKey(officeId, purpose));
    }
    advisoryLock.lockAllForTransaction(keys);
  }

  static String consentLockKey(Long officeId, SubprocessingPurpose purpose) {
    return "privacy:subprocessing-consent:" + officeId + ":" + purpose.name();
  }

  private void requireReader(StaffPrincipal principal) {
    requireCurrentMember(principal);
    // 모든 기록·철회가 두 목적을 함께 잠그므로 한 공유 잠금으로도 조회 도중의 변경을 막는다.
    advisoryLock.lockSharedForTransaction(
        consentLockKey(principal.officeId(), SubprocessingPurpose.SERVICE_INFRA));
  }

  private void requireOwner(StaffPrincipal principal) {
    requireCurrentMember(principal);
    if (!canManage(principal)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private void requireCurrentMember(StaffPrincipal principal) {
    if (principal.officeId() == null
        || principal.membershipId() == null
        || principal.userId() == null
        || principal.role() == null) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    officeLock.lockShared(principal.officeId());
    if (!repository.lockCurrentMember(
        principal.officeId(),
        principal.membershipId(),
        principal.userId(),
        principal.role().name())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private boolean canManage(StaffPrincipal principal) {
    return principal.role() == StaffRole.OWNER
        || (principal.role() == StaffRole.AGENT
            && coOwners.allows(
                principal.officeId(),
                principal.membershipId(),
                CoOwnerAuthority.Permission.CONSENT));
  }

  private static String recordedRole(StaffPrincipal principal) {
    return principal.role() == StaffRole.OWNER ? "OWNER" : "CO_OWNER";
  }

  private static List<SubprocessingPurpose> parsePurposes(JsonNode body) {
    JsonNode node = body.get("purposeCodes");
    if (node == null || node.isNull()) {
      throw CustomerInput.invalid("purposeCodes", FieldErrorCode.REQUIRED, "필수 항목입니다.");
    }
    if (!node.isArray() || node.isEmpty() || node.size() > SubprocessingPurpose.values().length) {
      throw CustomerInput.invalid(
          "purposeCodes", FieldErrorCode.OUT_OF_RANGE, "목적 코드는 1개 이상 2개 이하의 배열이어야 합니다.");
    }
    List<SubprocessingPurpose> purposes = new ArrayList<>();
    for (JsonNode item : node) {
      SubprocessingPurpose purpose = null;
      if (item.isString()) {
        for (SubprocessingPurpose candidate : SubprocessingPurpose.values()) {
          if (candidate.name().equals(item.asString())) {
            purpose = candidate;
          }
        }
      }
      if (purpose == null) {
        throw CustomerInput.invalid("purposeCodes", FieldErrorCode.INVALID_VALUE, "알 수 없는 목적입니다.");
      }
      if (purposes.contains(purpose)) {
        throw CustomerInput.invalid("purposeCodes", FieldErrorCode.INVALID_VALUE, "중복된 목적입니다.");
      }
      purposes.add(purpose);
    }
    purposes.sort(null);
    return purposes;
  }
}
