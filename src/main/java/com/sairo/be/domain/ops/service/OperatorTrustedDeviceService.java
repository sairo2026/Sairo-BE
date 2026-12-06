package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.ops.entity.OperatorStatus;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OperatorTrustedDeviceRepository;
import com.sairo.be.domain.ops.repository.OperatorTrustedDeviceRepository.Device;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorDeviceActivity;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.support.TokenGenerator;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OperatorTrustedDeviceService implements OperatorDeviceActivity {

  static final Duration IDLE = Duration.ofDays(30);
  static final Duration MAXIMUM = Duration.ofDays(90);
  private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
  private static final Pattern VERSION_NUMBER = Pattern.compile("[0-9]+(?:[._][0-9]+)*");
  private static final int MAX_DEVICES = 10;

  public record Credential(
      UUID deviceId, String token, Instant expiresAt, OperatorPrincipal principal) {
    @Override
    public String toString() {
      return "OperatorTrustedDeviceCredential[redacted]";
    }
  }

  public record Item(
      UUID id,
      String label,
      Instant createdAt,
      Instant lastActiveAt,
      Instant expiresAt,
      boolean current) {}

  private final OperatorAccountRepository accounts;
  private final OperatorTrustedDeviceRepository devices;
  private final OpsAuditLogRepository audit;
  private final TokenGenerator tokens;
  private final Clock clock;
  private final boolean enabled;

  public OperatorTrustedDeviceService(
      OperatorAccountRepository accounts,
      OperatorTrustedDeviceRepository devices,
      OpsAuditLogRepository audit,
      TokenGenerator tokens,
      Clock clock,
      @Value("${app.ops.trusted-device.enabled:false}") boolean enabled) {
    this.accounts = accounts;
    this.devices = devices;
    this.audit = audit;
    this.tokens = tokens;
    this.clock = clock;
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  @Transactional
  public Credential enroll(long owner, String label, String userAgent, String previousToken) {
    requireEnabled();
    var account =
        accounts
            .lockById(owner)
            .filter(this::active)
            .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
    Instant now = clock.instant();
    if (isToken(previousToken)) {
      devices
          .token(digest(previousToken))
          .filter(token -> token.operatorId() == owner)
          .ifPresent(token -> revokeDevice(token.deviceId(), owner, now, "REPLACED"));
    }
    if (devices.activeDevices(owner, now, now.minus(IDLE)).size() >= MAX_DEVICES) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    UUID id = UUID.randomUUID();
    Instant expiresAt = now.plus(MAXIMUM);
    devices.create(new Device(id, owner, label, agentHash(userAgent), now, now, expiresAt, null));
    audit(owner, id, "ENROLLED", now);
    return issue(id, expiresAt, account);
  }

  @Transactional
  public Optional<Credential> rotate(String rawToken, String userAgent, Long currentOwner) {
    if (!enabled || !isToken(rawToken)) {
      return Optional.empty();
    }
    String hash = digest(rawToken);
    var original = devices.token(hash).orElse(null);
    if (original == null || (currentOwner != null && currentOwner != original.operatorId())) {
      return Optional.empty();
    }
    // 역할 변경 및 비활성화와 동일하게 계정을 먼저 잠근다.
    var account = accounts.lockById(original.operatorId()).filter(this::active).orElse(null);
    Device device = devices.lock(original.deviceId()).orElse(null);
    Instant now = clock.instant();
    if (account == null || device == null || !valid(device, now)) {
      return Optional.empty();
    }
    var token = devices.token(hash).orElseThrow();
    if (token.consumed()) {
      revokeDevice(device.id(), device.operatorId(), now, "REPLAY");
      return Optional.empty();
    }
    if (!device.userAgentHash().equals(agentHash(userAgent))) {
      revokeDevice(device.id(), device.operatorId(), now, "CONTEXT_CHANGED");
      return Optional.empty();
    }
    if (!devices.recordActivity(
        device.id(), device.operatorId(), device.userAgentHash(), now, now.minus(IDLE))) {
      return Optional.empty();
    }
    devices.consume(hash, now);
    return Optional.of(issue(device.id(), device.expiresAt(), account));
  }

  @Override
  public boolean recordActivity(UUID id, long owner, String userAgent) {
    Instant now = clock.instant();
    return enabled && devices.recordActivity(id, owner, agentHash(userAgent), now, now.minus(IDLE));
  }

  public List<Item> list(long owner, UUID current) {
    requireEnabled();
    Instant now = clock.instant();
    return devices.activeDevices(owner, now, now.minus(IDLE)).stream()
        .map(
            device ->
                new Item(
                    device.id(),
                    device.label(),
                    device.createdAt(),
                    device.lastActiveAt(),
                    device.expiresAt(),
                    device.id().equals(current)))
        .toList();
  }

  @Transactional
  public void revoke(long owner, UUID id) {
    requireEnabled();
    revokeDevice(id, owner, clock.instant(), "REVOKED");
  }

  @Transactional
  public boolean revokeForAccountSwitch(long authenticatedOperator, String rawToken) {
    if (!isToken(rawToken)) {
      return false;
    }
    var previous = devices.token(digest(rawToken)).orElse(null);
    if (previous == null) {
      return true;
    }
    if (previous.operatorId() == authenticatedOperator) {
      return false;
    }
    accounts.lockById(previous.operatorId());
    revokeDevice(previous.deviceId(), previous.operatorId(), clock.instant(), "ACCOUNT_SWITCH");
    return true;
  }

  @Transactional
  public void revokeOnLogout(long owner, String rawToken, UUID current) {
    if (current == null && !isToken(rawToken)) {
      return;
    }
    accounts.lockById(owner).orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
    Instant now = clock.instant();
    if (current != null) {
      revokeDevice(current, owner, now, "LOGOUT");
    }
    if (isToken(rawToken)) {
      devices
          .token(digest(rawToken))
          .filter(token -> token.operatorId() == owner)
          .ifPresent(token -> revokeDevice(token.deviceId(), owner, now, "LOGOUT"));
    }
  }

  @Transactional
  public void revokeAllLocked(long owner) {
    requireEnabled();
    accounts.lockById(owner).orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
    revokeAll(owner, owner, clock.instant());
  }

  public void revokeAll(long actor, long owner, Instant now) {
    if (devices.revokeAll(owner, now) > 0) {
      audit.insert(actor, "OPERATOR_TRUSTED_DEVICE_ALL_REVOKED", "OPERATOR", owner, null, now);
    }
  }

  @Scheduled(cron = "0 26 4 * * *", zone = "Asia/Seoul")
  @SchedulerLock(
      name = "operator-trusted-device-expiry",
      lockAtMostFor = "PT15M",
      lockAtLeastFor = "PT1M")
  public void purgeExpired() {
    devices.purgeExpired(clock.instant());
  }

  static boolean valid(Device device, Instant now) {
    return device.revokedAt() == null
        && now.isBefore(device.expiresAt())
        && now.isBefore(device.lastActiveAt().plus(IDLE));
  }

  private Credential issue(UUID id, Instant expiresAt, OperatorAccountRepository.Row account) {
    String token = tokens.randomToken();
    devices.addToken(id, digest(token));
    return new Credential(
        id,
        token,
        expiresAt,
        new OperatorPrincipal(account.id(), account.name(), accounts.roles(account.id())));
  }

  private boolean active(OperatorAccountRepository.Row account) {
    return account.status() == OperatorStatus.ACTIVE;
  }

  private void revokeDevice(UUID id, long owner, Instant now, String reason) {
    if (devices.revoke(id, owner, now)) {
      audit(owner, id, reason, now);
    }
  }

  private void audit(long owner, UUID device, String event, Instant now) {
    audit.insert(
        owner, "OPERATOR_TRUSTED_DEVICE_" + event, "OPERATOR", owner, device.toString(), now);
  }

  private void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  private static boolean isToken(String value) {
    return value != null && TOKEN_FORMAT.matcher(value).matches();
  }

  /**
   * 브라우저 종류·운영체제 문맥만 묶는다. 브라우저 자동 업데이트로 버전 숫자만 바뀌었을 때 신뢰 기기가 풀려 OTP를 다시 요구하지 않도록 숫자 버전은 지우고 해시한다.
   * 실제 기기 묶음은 HttpOnly 쿠키 토큰의 1회용 회전과 재사용 감지가 맡는다.
   */
  static String agentHash(String userAgent) {
    return digest(normalizeAgent(userAgent));
  }

  static String normalizeAgent(String userAgent) {
    if (userAgent == null) {
      return "";
    }
    return VERSION_NUMBER.matcher(userAgent).replaceAll("").replaceAll("\\s+", " ").strip();
  }

  private static String digest(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }
}
