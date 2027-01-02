package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.dto.request.DeviceRegisterRequest;
import com.sairo.be.domain.auth.entity.MobilePlatform;
import com.sairo.be.domain.auth.repository.MobileDeviceRepository;
import com.sairo.be.domain.auth.repository.MobileDeviceRepository.DeviceRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.PrincipalSessions;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TextCipher;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class MobileDeviceServiceTest {

  private static final String TOKEN = "push-token-".repeat(4);
  private static final String SESSION = "session-1";

  private final MobileDeviceRepository repository = mock(MobileDeviceRepository.class);
  private final TextCipher cipher = mock(TextCipher.class);
  private final AdvisoryLock advisoryLock = mock(AdvisoryLock.class);
  private final PrincipalSessions principalSessions = mock(PrincipalSessions.class);
  private final MobileDeviceService service =
      new MobileDeviceService(
          repository,
          cipher,
          advisoryLock,
          mock(RequestRateLimiter.class),
          principalSessions,
          new MobileProperties(
              MobileProperties.defaults().ios(), MobileProperties.defaults().android(), 10, true),
          Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC));
  private final StaffPrincipal principal = new StaffPrincipal(1L, 10L, 20L, "직원", StaffRole.AGENT);

  private static DeviceRegisterRequest request() {
    return new DeviceRegisterRequest(MobilePlatform.ANDROID, TOKEN, 1, null, null);
  }

  @BeforeEach
  void sessionIsActive() {
    when(principalSessions.isActive(SESSION)).thenReturn(true);
    when(repository.lockApprovedMembership(10L, 1L, 20L)).thenReturn(true);
  }

  @Test
  void 요청_세션이_이미_끝났으면_기기를_저장하지_않는다() {
    when(principalSessions.isActive("gone")).thenReturn(false);

    assertThatThrownBy(() -> service.register(principal, "gone", request()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.UNAUTHENTICATED));
    assertThatThrownBy(() -> service.register(principal, null, request()))
        .isInstanceOf(BusinessException.class);

    verify(repository, never()).countOthers(anyLong(), anyString());
    verify(repository, never())
        .upsert(
            any(),
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyInt(),
            any(),
            any(),
            any(),
            any(),
            any());
  }

  @Test
  void 현재_소속이_승인_상태가_아니면_계정_잠금을_잡지_않는다() {
    when(repository.lockApprovedMembership(10L, 1L, 20L)).thenReturn(false);

    assertThatThrownBy(() -> service.register(principal, SESSION, request()))
        .isInstanceOf(BusinessException.class);

    verify(advisoryLock, never()).lockForTransaction(anyString());
  }

  @Test
  void 현재_소속이_승인_상태가_아니면_기기를_저장하지_않는다() {
    when(repository.lockApprovedMembership(10L, 1L, 20L)).thenReturn(false);

    assertThatThrownBy(() -> service.register(principal, SESSION, request()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));

    verify(repository, never())
        .upsert(
            any(),
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyInt(),
            any(),
            any(),
            any(),
            any(),
            any());
    verify(repository, never()).countOthers(anyLong(), anyString());
  }

  @Test
  void 소속_정보가_없는_주체는_저장하지_않고_잠금도_시도하지_않는다() {
    StaffPrincipal noMembership = new StaffPrincipal(1L, null, null, "직원", StaffRole.AGENT);

    assertThatThrownBy(() -> service.register(noMembership, SESSION, request()))
        .isInstanceOf(BusinessException.class);

    verify(repository, never()).lockApprovedMembership(any(), any(), any());
    verify(repository, never())
        .upsert(
            any(),
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyInt(),
            any(),
            any(),
            any(),
            any(),
            any());
  }

  @Test
  void 승인된_소속이면_구성원_행_공유_잠금을_잡은_뒤_저장한다() {
    when(repository.lockApprovedMembership(10L, 1L, 20L)).thenReturn(true);
    when(repository.countOthers(eq(1L), anyString())).thenReturn(0L);
    when(cipher.encrypt(TOKEN)).thenReturn("cipher");
    Instant now = Instant.parse("2026-12-27T00:00:00Z");
    when(repository.upsert(
            eq(1L),
            eq(20L),
            eq("ANDROID"),
            anyString(),
            eq("cipher"),
            eq(1),
            any(),
            any(),
            any(),
            any(),
            any()))
        .thenReturn(new DeviceRow(3L, "ANDROID", 1, null, null, now, now, true));

    MobileDeviceService.Registration result = service.register(principal, SESSION, request());

    assertThat(result.created()).isTrue();
    InOrder order = inOrder(advisoryLock, repository, principalSessions);
    order.verify(repository).lockApprovedMembership(10L, 1L, 20L);
    order.verify(advisoryLock).lockForTransaction("mobile-device:1");
    order.verify(principalSessions).isActive(SESSION);
    order
        .verify(repository)
        .upsert(
            eq(1L),
            eq(20L),
            eq("ANDROID"),
            anyString(),
            eq("cipher"),
            eq(1),
            any(),
            any(),
            any(),
            any(),
            any());
  }
}
