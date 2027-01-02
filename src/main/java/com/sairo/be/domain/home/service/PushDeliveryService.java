package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.entity.PushCategory;
import com.sairo.be.domain.home.repository.NotificationAccessRepository;
import com.sairo.be.domain.home.repository.NotificationAccessRepository.Access;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository;
import com.sairo.be.domain.home.repository.PushDeliveryRepository;
import com.sairo.be.domain.home.repository.PushDeliveryRepository.Claimed;
import com.sairo.be.domain.home.repository.PushPreferenceRepository;
import com.sairo.be.global.port.PushSender;
import com.sairo.be.global.port.PushSender.Outcome;
import com.sairo.be.global.port.PushSender.PushMessage;
import com.sairo.be.global.port.PushSender.Result;
import com.sairo.be.global.support.NotificationFeed;
import com.sairo.be.global.support.NotificationFeed.Window;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class PushDeliveryService {

  static final Duration LONGEST_GAP = Duration.ofMinutes(5);
  static final Duration LIFETIME = Duration.ofHours(24);
  static final Duration DEVICE_LIFETIME = Duration.ofDays(30);
  static final Duration RECORD_LIFETIME = Duration.ofDays(30);
  static final Duration RUN_BUDGET = Duration.ofSeconds(10);
  static final Duration PAUSE = Duration.ofMinutes(5);
  static final Duration THROTTLE_PAUSE = Duration.ofMinutes(1);
  static final int BATCH = 20;
  static final int MOST_PER_RUN = 100;
  static final int CONTRACT_HOUR = 9;
  static final List<Duration> RETRY_DELAYS =
      List.of(
          Duration.ofMinutes(1),
          Duration.ofMinutes(5),
          Duration.ofMinutes(30),
          Duration.ofHours(2),
          Duration.ofHours(6));

  private static final Logger log = LoggerFactory.getLogger(PushDeliveryService.class);

  private final PushDeliveryRepository repository;
  private final PushPreferenceRepository preferences;
  private final NotificationAccessRepository access;
  private final NotificationDeliveryRepository emails;
  private final NotificationFeed feed;
  private final PushSender sender;
  private final PushAudience audience;
  private final TextCipher cipher;
  private final Clock clock;
  private volatile Instant pausedUntil = Instant.EPOCH;
  private volatile boolean stopping;
  private volatile Instant cleanedAt = Instant.EPOCH;

  public PushDeliveryService(
      PushDeliveryRepository repository,
      PushPreferenceRepository preferences,
      NotificationAccessRepository access,
      NotificationDeliveryRepository emails,
      NotificationFeed feed,
      PushSender sender,
      PushAudience audience,
      TextCipher cipher,
      Clock clock) {
    this.repository = repository;
    this.preferences = preferences;
    this.access = access;
    this.emails = emails;
    this.feed = feed;
    this.sender = sender;
    this.audience = audience;
    this.cipher = cipher;
    this.clock = clock;
  }

  public int run() {
    if (!sender.ready() || audience.nobody()) {
      return 0;
    }
    Instant now = clock.instant();
    Window window = feed.enter(audience.feedName(), now, LONGEST_GAP);
    if (window.started()) {
      repository.expireAllPending(now);
    }
    cleanUp(now);
    repository.expirePending(now);
    Instant oldest = now.minus(LIFETIME);
    repository.fanOut(
        window.activeSince().isAfter(oldest) ? window.activeSince() : oldest,
        now.minus(DEVICE_LIFETIME),
        now,
        PushCategory.pushedTypes(),
        PushCategory.CONTRACT.typeNames(),
        TimeRules.displayDate(now)
            .atTime(CONTRACT_HOUR, 0)
            .atZone(TimeRules.DISPLAY_ZONE)
            .toInstant(),
        LIFETIME,
        audience.everyone(),
        audience.offices());
    return sendDue();
  }

  public void stop() {
    stopping = true;
  }

  private boolean resting(long deadline) {
    return stopping || System.nanoTime() >= deadline || clock.instant().isBefore(pausedUntil);
  }

  private int sendDue() {
    long deadline = System.nanoTime() + RUN_BUDGET.toNanos();
    int sent = 0;
    for (int taken = 0; taken < MOST_PER_RUN && !resting(deadline); taken += BATCH) {
      UUID claim = UUID.randomUUID();
      List<Long> ids = repository.claimDue(clock.instant(), claim, BATCH);
      for (Long id : ids) {
        if (resting(deadline)) {
          break;
        }
        try {
          if (deliver(id, claim)) {
            sent++;
          }
        } catch (RuntimeException e) {
          log.error("푸시 처리 실패 deliveryId={} 유형={}", id, e.getClass().getSimpleName());
          repository
              .load(id, claim)
              .ifPresent(row -> again(row, "INTERNAL_ERROR", null, clock.instant()));
        }
      }
      repository.release(claim, clock.instant());
      if (ids.size() < BATCH) {
        break;
      }
    }
    return sent;
  }

  private boolean deliver(long id, UUID claim) {
    Optional<Claimed> claimed = repository.load(id, claim);
    if (claimed.isEmpty()) {
      return false;
    }
    Claimed row = claimed.get();
    Instant now = clock.instant();
    if (!row.expiresAt().isAfter(now)) {
      repository.finish(row, "EXPIRED", "EXPIRED", now);
      return false;
    }
    Optional<PushCategory> category = PushCategory.ofType(row.type());
    String block = category.isEmpty() ? "NOT_PUSHED" : block(row, category.get(), now);
    if (block != null) {
      repository.finish(row, "SKIPPED", block, now);
      return false;
    }
    Result result =
        sender.send(
            new PushMessage(
                "FID".equals(row.tokenKind()),
                cipher.decrypt(row.tokenCipher()),
                row.notificationId(),
                category.get().title(),
                category.get().body(),
                category.get().mandatory(),
                row.expiresAt()));
    record(row, result, clock.instant());
    return result.outcome() == Outcome.ACCEPTED;
  }

  private String block(Claimed row, PushCategory category, Instant now) {
    if (row.deviceId() == null
        || !row.deviceSession()
        || row.deviceUserId() != row.recipientUserId()
        || !row.registeredAt().isAfter(now.minus(DEVICE_LIFETIME))) {
      return "DEVICE_INACTIVE";
    }
    if (!audience.everyone()
        && ((row.officeId() != null && !audience.includes(row.officeId()))
            || !audience.includes(repository.officeOf(row.recipientUserId()).orElse(null)))) {
      return "NOT_IN_AUDIENCE";
    }
    if (row.read()) {
      return "ALREADY_READ";
    }
    if (!category.mandatory()
        && !preferences.optionalCategories(row.recipientUserId()).get(category)) {
      return "OPTED_OUT";
    }
    Access found =
        access
            .find(row.notificationId(), row.recipientUserId())
            .map(NotificationAccessRepository.Opened::access)
            .orElse(Access.UNAVAILABLE);
    if (found != Access.ALLOWED) {
      return "NOT_AUTHORIZED";
    }
    if (repository.outdated(row.notificationId(), category.typeNames())
        || (row.officeId() != null
            && row.eventCode() != null
            && NotificationEmailFreshness.isStale(
                row.eventCode(), emails.subscriptionState(row.officeId())))) {
      return "SUPERSEDED";
    }
    return null;
  }

  private void record(Claimed row, Result result, Instant now) {
    switch (result.outcome()) {
      case ACCEPTED -> repository.accept(row, now);
      case UNREGISTERED -> {
        repository.finish(row, "FAILED", result.code(), now);
        repository.forgetDevice(row);
      }
      case REJECTED -> {
        log.warn("푸시 거절 deliveryId={} code={}", row.id(), result.code());
        repository.finish(row, "FAILED", result.code(), now);
      }
      case RETRY -> again(row, result.code(), result.retryAfter(), now);
      case THROTTLED -> {
        Duration wait = longer(THROTTLE_PAUSE, result.retryAfter());
        pausedUntil = now.plus(wait);
        repository.retry(row, pausedUntil, false, result.code(), now);
        log.warn("푸시 속도 제한 code={}", result.code());
      }
      case UNAUTHORIZED -> {
        pausedUntil = now.plus(PAUSE);
        repository.retry(row, pausedUntil, false, result.code(), now);
        log.error("푸시 자격이 거절되어 발송을 멈춥니다. code={}", result.code());
      }
    }
  }

  private void again(Claimed row, String code, Duration retryAfter, Instant now) {
    if (row.attempt() > RETRY_DELAYS.size()) {
      log.warn("푸시 재시도를 모두 썼습니다. deliveryId={} code={}", row.id(), code);
      repository.finish(row, "FAILED", code, now);
      return;
    }
    Instant next = now.plus(longer(RETRY_DELAYS.get(row.attempt() - 1), retryAfter));
    if (next.isBefore(row.expiresAt())) {
      repository.retry(row, next, true, code, now);
    } else {
      repository.finish(row, "EXPIRED", code, now);
    }
  }

  private static Duration longer(Duration base, Duration asked) {
    return asked != null && asked.compareTo(base) > 0 ? asked : base;
  }

  private void cleanUp(Instant now) {
    if (now.isBefore(cleanedAt.plus(Duration.ofHours(1)))) {
      return;
    }
    cleanedAt = now;
    repository.deleteFinishedBefore(now.minus(RECORD_LIFETIME));
    repository.forgetDevicesBefore(now.minus(DEVICE_LIFETIME));
  }
}
