package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.dto.request.AccountDeviceRegisterRequest;
import com.sairo.be.domain.auth.dto.request.DeviceRegisterRequest;
import com.sairo.be.domain.auth.dto.request.DeviceUnregisterRequest;
import com.sairo.be.domain.auth.dto.response.DeviceListResponse;
import com.sairo.be.domain.auth.dto.response.DeviceResponse;
import com.sairo.be.domain.auth.entity.PushTokenKind;
import com.sairo.be.domain.auth.repository.MobileDeviceRepository;
import com.sairo.be.domain.auth.repository.MobileDeviceRepository.DeviceRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.PrincipalSessions;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class MobileDeviceService {

  public record Registration(DeviceResponse device, boolean created) {}

  private final MobileDeviceRepository repository;
  private final TextCipher textCipher;
  private final AdvisoryLock advisoryLock;
  private final RequestRateLimiter rateLimiter;
  private final PrincipalSessions principalSessions;
  private final MobileProperties properties;
  private final Clock clock;

  public MobileDeviceService(
      MobileDeviceRepository repository,
      TextCipher textCipher,
      AdvisoryLock advisoryLock,
      RequestRateLimiter rateLimiter,
      PrincipalSessions principalSessions,
      MobileProperties properties,
      Clock clock) {
    this.repository = repository;
    this.textCipher = textCipher;
    this.advisoryLock = advisoryLock;
    this.rateLimiter = rateLimiter;
    this.principalSessions = principalSessions;
    this.properties = properties;
    this.clock = clock;
  }

  @Transactional
  public Registration register(
      StaffPrincipal principal, String sessionId, DeviceRegisterRequest request) {
    return register(
        principal,
        sessionId,
        new AccountDeviceRegisterRequest(
            request.platform(),
            PushTokenKind.FCM_TOKEN,
            request.token(),
            request.appBuild(),
            request.appVersion(),
            request.deviceLabel()),
        true);
  }

  @Transactional
  public Registration registerAccount(
      StaffPrincipal principal, String sessionId, AccountDeviceRegisterRequest request) {
    return register(principal, sessionId, request, false);
  }

  private Registration register(
      StaffPrincipal principal,
      String sessionId,
      AccountDeviceRegisterRequest request,
      boolean memberOnly) {
    if (!properties.deviceRegistrationEnabled()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    rateLimiter.hit(MobileRateLimits.DEVICE_WRITE_USER, "user:" + principal.userId());
    String appVersion =
        blankToNull(InputRules.optionalText("appVersion", request.appVersion(), 30));
    String deviceLabel =
        blankToNull(InputRules.optionalText("deviceLabel", request.deviceLabel(), 60));
    String tokenHash = HmacSupport.sha256Hex(request.token());
    boolean member =
        principal.membershipId() != null
            && principal.officeId() != null
            && repository.lockApprovedMembership(
                principal.membershipId(), principal.userId(), principal.officeId());
    if (memberOnly && !member) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    advisoryLock.lockForTransaction(MobileDeviceRepository.lockKey(principal.userId()));
    String sessionHash = sessionId == null ? null : HmacSupport.sha256Hex(sessionId);
    if (sessionHash != null) {
      advisoryLock.lockForTransaction(MobileDeviceRepository.sessionLockKey(sessionHash));
    }
    if (!principalSessions.isActive(sessionId)) {
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    }
    if (repository.countOthers(principal.userId(), tokenHash) >= properties.maxDevicesPerUser()) {
      throw new BusinessException(ErrorCode.DEVICE_LIMIT_EXCEEDED);
    }
    DeviceRow row =
        repository.upsert(
            principal.userId(),
            member ? principal.officeId() : null,
            request.platform().name(),
            tokenHash,
            textCipher.encrypt(request.token()),
            request.appBuild(),
            appVersion,
            deviceLabel,
            (request.tokenKind() == null ? PushTokenKind.FCM_TOKEN : request.tokenKind()).name(),
            sessionHash,
            clock.instant());
    return new Registration(toResponse(row), row.inserted());
  }

  @Transactional(readOnly = true)
  public DeviceListResponse list(StaffPrincipal principal) {
    return new DeviceListResponse(
        repository.listOf(principal.userId()).stream()
            .map(MobileDeviceService::toResponse)
            .toList());
  }

  @Transactional
  public void unregister(StaffPrincipal principal, Long deviceId) {
    rateLimiter.hit(MobileRateLimits.DEVICE_WRITE_USER, "user:" + principal.userId());
    if (!repository.deleteOwned(deviceId, principal.userId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  @Transactional
  public void unregisterByToken(StaffPrincipal principal, DeviceUnregisterRequest request) {
    unregisterByToken(principal, request.token());
  }

  @Transactional
  public void unregisterByToken(StaffPrincipal principal, String token) {
    rateLimiter.hit(MobileRateLimits.DEVICE_WRITE_USER, "user:" + principal.userId());
    repository.deleteOwnedByHash(HmacSupport.sha256Hex(token), principal.userId());
  }

  private static String blankToNull(String value) {
    return value == null || value.isEmpty() ? null : value;
  }

  private static DeviceResponse toResponse(DeviceRow row) {
    return new DeviceResponse(
        row.id(),
        row.platform(),
        row.appBuild(),
        row.appVersion(),
        row.deviceLabel(),
        TimeRules.toDisplayOffset(row.createdAt()),
        TimeRules.toDisplayOffset(row.lastRegisteredAt()));
  }
}
