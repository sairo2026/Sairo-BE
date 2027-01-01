package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.customer.service.GuestEmailSendLock;
import com.sairo.be.domain.visit.dto.response.GuestConsentResponses.Change;
import com.sairo.be.domain.visit.dto.response.GuestConsentResponses.Copy;
import com.sairo.be.domain.visit.dto.response.GuestConsentResponses.PurposeState;
import com.sairo.be.domain.visit.dto.response.GuestConsentResponses.Status;
import com.sairo.be.domain.visit.entity.CustomerVisitPreference;
import com.sairo.be.domain.visit.repository.CustomerVisitPreferenceRepository;
import com.sairo.be.domain.visit.repository.GuestConsentRepository;
import com.sairo.be.domain.visit.repository.GuestConsentRepository.CoordinationOwner;
import com.sairo.be.domain.visit.repository.GuestConsentRepository.Event;
import com.sairo.be.domain.visit.repository.VisitCustomerLinkRepository.LinkHead;
import com.sairo.be.domain.visit.service.GuestConsentLedger.Definition;
import com.sairo.be.domain.visit.service.GuestConsentLedger.State;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * 비회원 고객이 링크 화면에서 선택 동의를 조회·기록·철회한다. 로그인 없이 링크 토큰만으로 하며 정보주체는 링크가 가리키는 사무소의 고객 한 명이다. 이메일 인증 동의는 이
 * 화면에서 기록하고, 기본 방문 선호 동의는 이메일 인증 세션의 선호 저장이 기록하며 이 화면에서는 철회만 한다.
 */
@Profile("!migrate")
@Service
public class GuestConsentService {

  private static final Set<String> RECORD_KEYS =
      Set.of("noticeVersion", "copyVersion", "purposeCodes");
  private static final Set<String> WITHDRAW_KEYS = Set.of("purposeCodes");
  private static final String LINK_SCREEN = "LINK_SCREEN";
  private static final String NOT_SAVED = "CONSENT_NOT_SAVED";

  private record Subject(Long officeId, Long customerId, Long linkId, String subject) {}

  private final PublicLinkResolver resolver;
  private final GuestConsentRepository repository;
  private final GuestConsentLedger ledger;
  private final GuestEmailSendLock sendLock;
  private final GuestConsentSettings settings;
  private final CustomerLinkNoticeProvider noticeProvider;
  private final CustomerVisitPreferenceRepository preferences;
  private final CustomerVisitPortalService portal;
  private final Clock clock;

  public GuestConsentService(
      PublicLinkResolver resolver,
      GuestConsentRepository repository,
      GuestConsentLedger ledger,
      GuestEmailSendLock sendLock,
      GuestConsentSettings settings,
      CustomerLinkNoticeProvider noticeProvider,
      CustomerVisitPreferenceRepository preferences,
      CustomerVisitPortalService portal,
      Clock clock) {
    this.resolver = resolver;
    this.repository = repository;
    this.ledger = ledger;
    this.sendLock = sendLock;
    this.settings = settings;
    this.noticeProvider = noticeProvider;
    this.preferences = preferences;
    this.portal = portal;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public Status status(String token, String clientIp) {
    Subject subject = subject(token, clientIp, false, settings.enabled());
    return build(subject);
  }

  @Transactional
  public Change record(String token, JsonNode body, String clientIp) {
    return savedOrRetry(() -> recordNow(token, body, clientIp));
  }

  private Change recordNow(String token, JsonNode body, String clientIp) {
    if (!settings.enabled()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    CustomerInput.requireObject(body, RECORD_KEYS);
    String noticeVersion = CustomerInput.requiredText(body, "noticeVersion", 50, false);
    String copyVersion = CustomerInput.requiredText(body, "copyVersion", 50, false);
    List<GuestConsentPurpose> purposes = parsePurposes(body);
    if (purposes.stream()
        .anyMatch(purpose -> purpose != GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION)) {
      throw CustomerInput.invalid(
          "purposeCodes", FieldErrorCode.NOT_ALLOWED, "이 화면에서는 이메일 인증 동의만 기록할 수 있습니다.");
    }
    Subject subject = subject(token, clientIp, true, true);
    if (!noticeProvider.current().noticeVersion().equals(noticeVersion)) {
      throw new BusinessException(ErrorCode.NOTICE_VERSION_CHANGED);
    }
    sendLock.holdToChangeRefusal(subject.officeId());
    ledger.lock(subject.officeId(), subject.subject(), purposes);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    boolean changed = false;
    for (GuestConsentPurpose purpose : purposes) {
      Definition definition = ledger.definition(purpose);
      if (purpose == GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION
          && definition.providerListVersion() == null) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      if (!definition.copyVersion().equals(copyVersion)) {
        throw new BusinessException(ErrorCode.NOTICE_VERSION_CHANGED);
      }
      State state =
          ledger.state(
              ledger.effective(subject.officeId(), subject.customerId(), purpose), definition);
      if (state != State.CONSENTED) {
        ledger.appendConsent(
            subject.officeId(), subject.subject(), subject.linkId(), definition, now);
        changed = true;
      }
    }
    if (changed && purposes.contains(GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION)) {
      portal.discardPendingCodes(subject.officeId(), subject.customerId());
    }
    return new Change(changed, build(subject));
  }

  @Transactional
  public Change withdraw(String token, JsonNode body, String clientIp) {
    return savedOrRetry(() -> withdrawNow(token, body, clientIp));
  }

  private Change savedOrRetry(Supplier<Change> change) {
    try {
      sendLock.limitWait();
      return change.get();
    } catch (DataAccessException e) {
      if (AdvisoryLock.waitedTooLong(e)) {
        throw BusinessException.withDetails(
            ErrorCode.RATE_LIMITED,
            Map.of(
                "retryAfterSeconds",
                GuestEmailFeedbackStore.BUSY_RETRY_SECONDS,
                "reason",
                NOT_SAVED));
      }
      throw e;
    }
  }

  private Change withdrawNow(String token, JsonNode body, String clientIp) {
    CustomerInput.requireObject(body, WITHDRAW_KEYS);
    List<GuestConsentPurpose> purposes = parsePurposes(body);
    Subject subject = subject(token, clientIp, false, false);
    boolean evidence = subject.subject() != null;
    if (evidence) {
      if (purposes.contains(GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION)) {
        sendLock.holdToChangeRefusal(subject.officeId());
      }
      ledger.lock(subject.officeId(), subject.subject(), purposes);
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    boolean changed = false;
    for (GuestConsentPurpose purpose : purposes) {
      Optional<Event> latest =
          evidence
              ? ledger.latest(subject.officeId(), subject.subject(), purpose)
              : Optional.empty();
      boolean consented = latest.isPresent() && "CONSENT".equals(latest.get().eventType());
      boolean preferenceDeactivated =
          purpose == GuestConsentPurpose.CUSTOMER_DEFAULT_VISIT_PREFERENCE
              && deactivatePreference(subject, now);
      if (!evidence) {
        changed |= preferenceDeactivated;
      } else if (consented || preferenceDeactivated) {
        Definition definition =
            consented ? definitionOf(purpose, latest.get()) : ledger.definition(purpose);
        ledger.appendWithdrawal(
            subject.officeId(), subject.subject(), subject.linkId(), definition, LINK_SCREEN, now);
        changed = true;
      }
      if (purpose == GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION) {
        portal.discardPendingCode(token);
        portal.discardPendingCodes(subject.officeId(), subject.customerId());
      }
    }
    return new Change(changed, build(subject));
  }

  private boolean deactivatePreference(Subject subject, Instant now) {
    Optional<CustomerVisitPreference> preference =
        preferences.findForUpdate(subject.officeId(), subject.customerId());
    if (preference.isEmpty() || !preference.get().isActive()) {
      return false;
    }
    preference.get().deactivate(now);
    preferences.saveAndFlush(preference.get());
    return true;
  }

  private static Definition definitionOf(GuestConsentPurpose purpose, Event event) {
    return new Definition(
        purpose,
        event.copyVersion(),
        event.copySha256(),
        event.providerListVersion(),
        event.providerScope());
  }

  private Subject subject(
      String token, String clientIp, boolean requireUnexpired, boolean requireKey) {
    LinkHead link = resolver.resolve(token, clientIp);
    if (requireUnexpired && !clock.instant().isBefore(link.getExpiresAt())) {
      throw new BusinessException(ErrorCode.PUBLIC_LINK_EXPIRED);
    }
    CoordinationOwner owner =
        repository
            .coordinationOwner(link.getCoordinationId())
            .orElseThrow(() -> new BusinessException(ErrorCode.PUBLIC_LINK_NOT_FOUND));
    String subjectKey =
        requireKey || ledger.subjectKeyConfigured()
            ? ledger.subject(owner.officeId(), owner.customerId())
            : null;
    return new Subject(owner.officeId(), owner.customerId(), link.getId(), subjectKey);
  }

  private Status build(Subject subject) {
    String noticeVersion = noticeProvider.current().noticeVersion();
    if (!settings.enabled() || subject.subject() == null) {
      return new Status(false, settings.customerEmailGate(), noticeVersion, List.of());
    }
    List<PurposeState> states = new ArrayList<>();
    for (GuestConsentPurpose purpose : GuestConsentPurpose.values()) {
      Definition definition = ledger.definition(purpose);
      Optional<Event> latest = ledger.effective(subject.officeId(), subject.customerId(), purpose);
      State state = ledger.state(latest, definition);
      states.add(
          new PurposeState(
              purpose.name(),
              "OPTIONAL",
              state.name(),
              state == State.CONSENTED,
              new Copy(
                  definition.copyVersion(),
                  GuestConsentCopy.STATUS,
                  GuestConsentCopy.text(purpose),
                  definition.copySha256()),
              definition.providerListVersion(),
              definition.providerScope(),
              latest.map(event -> TimeRules.toDisplayOffset(event.recordedAt())).orElse(null),
              hasStoredData(subject, purpose)));
    }
    return new Status(true, settings.customerEmailGate(), noticeVersion, states);
  }

  private boolean hasStoredData(Subject subject, GuestConsentPurpose purpose) {
    if (purpose != GuestConsentPurpose.CUSTOMER_DEFAULT_VISIT_PREFERENCE) {
      return false;
    }
    LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul")));
    return preferences
        .findByOfficeIdAndCustomerId(subject.officeId(), subject.customerId())
        .filter(saved -> saved.isActive() && !saved.getRetentionUntil().isBefore(today))
        .isPresent();
  }

  private static List<GuestConsentPurpose> parsePurposes(JsonNode body) {
    JsonNode node = body.get("purposeCodes");
    if (node == null || node.isNull()) {
      throw CustomerInput.invalid("purposeCodes", FieldErrorCode.REQUIRED, "필수 항목입니다.");
    }
    if (!node.isArray() || node.isEmpty() || node.size() > GuestConsentPurpose.values().length) {
      throw CustomerInput.invalid(
          "purposeCodes", FieldErrorCode.OUT_OF_RANGE, "목적 코드는 1개 이상 2개 이하의 배열이어야 합니다.");
    }
    List<GuestConsentPurpose> purposes = new ArrayList<>();
    for (JsonNode item : node) {
      GuestConsentPurpose purpose = null;
      if (item.isString()) {
        for (GuestConsentPurpose candidate : GuestConsentPurpose.values()) {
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
