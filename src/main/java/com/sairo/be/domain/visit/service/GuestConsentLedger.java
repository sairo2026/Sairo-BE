package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.legal.service.SubprocessingConsentPolicy;
import com.sairo.be.domain.visit.repository.GuestConsentRepository;
import com.sairo.be.domain.visit.repository.GuestConsentRepository.Event;
import com.sairo.be.domain.visit.repository.GuestConsentRepository.NewEvent;
import com.sairo.be.domain.visit.repository.GuestRecipientGroupRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 비회원 고객 선택 동의의 추가 전용 기록과 현재 유효 판정이다. 정보주체는 사무소와 고객 식별값의 HMAC으로만 가리키므로 링크를 다시 발급해도 같은 고객의 동의를 이어서
 * 확인하고 토큰·연락처는 남지 않는다. 현재 문구 버전이나 수탁사 목록 버전이 기록과 다르면 다시 동의해야 한다.
 */
@Profile("!migrate")
@Component
public class GuestConsentLedger {

  public enum State {
    NOT_CONSENTED,
    CONSENTED,
    WITHDRAWN,
    RECONSENT_REQUIRED
  }

  public record Definition(
      GuestConsentPurpose purpose,
      String copyVersion,
      String copySha256,
      String providerListVersion,
      String providerScope) {}

  public static final String LINK_KIND = "CUSTOMER";

  private final GuestConsentRepository repository;
  private final GuestRecipientGroupRepository recipientGroup;
  private final SubprocessingConsentPolicy subprocessingPolicy;
  private final CustomerLinkNoticeProvider noticeProvider;
  private final AdvisoryLock advisoryLock;
  private final GuestConsentSettings settings;
  private final RequestRateLimiter rateLimiter;

  public GuestConsentLedger(
      GuestConsentRepository repository,
      GuestRecipientGroupRepository recipientGroup,
      SubprocessingConsentPolicy subprocessingPolicy,
      CustomerLinkNoticeProvider noticeProvider,
      AdvisoryLock advisoryLock,
      GuestConsentSettings settings,
      RequestRateLimiter rateLimiter) {
    this.repository = repository;
    this.recipientGroup = recipientGroup;
    this.subprocessingPolicy = subprocessingPolicy;
    this.noticeProvider = noticeProvider;
    this.advisoryLock = advisoryLock;
    this.settings = settings;
    this.rateLimiter = rateLimiter;
  }

  public boolean subjectKeyConfigured() {
    return !settings.subjectHmacSecret().isEmpty();
  }

  public String subject(Long officeId, Long customerId) {
    if (settings.subjectHmacSecret().isEmpty()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    return HmacSupport.hmacHex(
        settings.subjectHmacSecret(), "guest-consent|CUSTOMER|" + officeId + ":" + customerId);
  }

  public Definition definition(GuestConsentPurpose purpose) {
    String providerVersion =
        purpose == GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION
            ? subprocessingPolicy
                .current()
                .map(requirement -> requirement.providerList().version())
                .orElse(null)
            : null;
    return new Definition(
        purpose,
        GuestConsentCopy.version(purpose),
        GuestConsentCopy.sha256(purpose),
        providerVersion,
        purpose.providerScope());
  }

  public Optional<Event> latest(Long officeId, String subject, GuestConsentPurpose purpose) {
    return repository.latest(officeId, subject, purpose.name());
  }

  public State state(Optional<Event> latest, Definition definition) {
    if (latest.isEmpty()) {
      return State.NOT_CONSENTED;
    }
    Event event = latest.get();
    if ("WITHDRAWAL".equals(event.eventType())) {
      return State.WITHDRAWN;
    }
    return event.copyVersion().equals(definition.copyVersion())
            && java.util.Objects.equals(
                event.providerListVersion(), definition.providerListVersion())
        ? State.CONSENTED
        : State.RECONSENT_REQUIRED;
  }

  public State state(Long officeId, Long customerId, GuestConsentPurpose purpose) {
    return state(effective(officeId, customerId, purpose), definition(purpose));
  }

  public State emailState(Long officeId, Long customerId, List<Long> people) {
    GuestConsentPurpose purpose = GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION;
    Optional<Event> own = latest(officeId, subject(officeId, customerId), purpose);
    return state(withdrawnByAnyone(officeId, own, people), definition(purpose));
  }

  public Optional<Event> effective(Long officeId, Long customerId, GuestConsentPurpose purpose) {
    Optional<Event> own = latest(officeId, subject(officeId, customerId), purpose);
    return purpose == GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION && isConsent(own)
        ? withdrawnByAnyone(officeId, own, recipientGroup.people(officeId, customerId))
        : own;
  }

  private Optional<Event> withdrawnByAnyone(Long officeId, Optional<Event> own, List<Long> people) {
    if (!isConsent(own) || people.size() == 1) {
      return own;
    }
    return repository
        .latestWithdrawal(
            officeId,
            people.stream().map(person -> subject(officeId, person)).toList(),
            GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION.name())
        .filter(withdrawal -> withdrawal.id() > own.get().id())
        .or(() -> own);
  }

  private static boolean isConsent(Optional<Event> event) {
    return event.isPresent() && "CONSENT".equals(event.get().eventType());
  }

  public void lock(Long officeId, String subject, List<GuestConsentPurpose> purposes) {
    advisoryLock.lockAllForTransaction(
        purposes.stream().map(purpose -> lockKey(officeId, subject, purpose)).toList());
  }

  public boolean tryLock(Long officeId, String subject, GuestConsentPurpose purpose) {
    return advisoryLock.tryLockForTransaction(lockKey(officeId, subject, purpose));
  }

  private static String lockKey(Long officeId, String subject, GuestConsentPurpose purpose) {
    return "privacy:guest-consent:" + officeId + ":" + subject + ":" + purpose.name();
  }

  public void appendConsent(
      Long officeId, String subject, Long linkId, Definition definition, Instant now) {
    rateLimiter.hit(VisitRateLimits.GUEST_CONSENT_WRITE_SUBJECT, subject);
    insertConsent(officeId, subject, linkId, definition, now);
  }

  public void appendConsent(
      Long officeId,
      String subject,
      Long linkId,
      Definition definition,
      Instant now,
      Duration lockWait) {
    rateLimiter.hit(VisitRateLimits.GUEST_CONSENT_WRITE_SUBJECT, subject, lockWait);
    insertConsent(officeId, subject, linkId, definition, now);
  }

  private void insertConsent(
      Long officeId, String subject, Long linkId, Definition definition, Instant now) {
    repository.insert(event(officeId, subject, linkId, definition, "CONSENT", null, now));
  }

  public void appendWithdrawal(
      Long officeId,
      String subject,
      Long linkId,
      Definition definition,
      String channel,
      Instant now) {
    repository.insert(event(officeId, subject, linkId, definition, "WITHDRAWAL", channel, now));
  }

  private NewEvent event(
      Long officeId,
      String subject,
      Long linkId,
      Definition definition,
      String eventType,
      String channel,
      Instant now) {
    CustomerLinkNoticeProvider.Notice notice = noticeProvider.current();
    return new NewEvent(
        officeId,
        subject,
        LINK_KIND,
        linkId,
        definition.purpose().name(),
        eventType,
        channel,
        definition.copyVersion(),
        definition.copySha256(),
        notice.noticeCode(),
        notice.noticeVersion(),
        definition.providerListVersion(),
        definition.providerScope(),
        now);
  }
}
