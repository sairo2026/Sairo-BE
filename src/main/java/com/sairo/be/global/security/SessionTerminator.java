package com.sairo.be.global.security;

import com.sairo.be.global.port.AppLoginCodePurge;
import com.sairo.be.global.port.MemberDevicePurge;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class SessionTerminator {

  private final FindByIndexNameSessionRepository<?> sessionRepository;
  private final MemberDevicePurge devicePurge;
  private final AppLoginCodePurge appLoginCodePurge;
  private final SessionEpoch sessionEpoch;

  public SessionTerminator(
      FindByIndexNameSessionRepository<?> sessionRepository,
      MemberDevicePurge devicePurge,
      AppLoginCodePurge appLoginCodePurge,
      SessionEpoch sessionEpoch) {
    this.sessionRepository = sessionRepository;
    this.devicePurge = devicePurge;
    this.appLoginCodePurge = appLoginCodePurge;
    this.sessionEpoch = sessionEpoch;
  }

  public int terminateAll(Long userId) {
    boolean advanced = tryAdvance(userId);
    var sessions = sessionRepository.findByPrincipalName(String.valueOf(userId));
    sessions.keySet().forEach(sessionRepository::deleteById);
    purgeDevices(userId, () -> devicePurge.purgeAll(userId));
    try {
      appLoginCodePurge.purgeAll(userId);
    } catch (RuntimeException e) {
      log.error("앱 로그인 코드 삭제에 실패했습니다. userId={}", userId, e);
    }
    if (!advanced && !tryAdvance(userId)) {
      throw new IllegalStateException("세션 세대를 올리지 못해 전체 종료를 끝내지 못했습니다.");
    }
    return sessions.size();
  }

  public void purgeSessionDevices(Long userId, String opaqueSessionId) {
    purgeDevices(userId, () -> devicePurge.purgeForOpaqueSession(userId, opaqueSessionId));
  }

  private static void purgeDevices(Long userId, Runnable purge) {
    try {
      purge.run();
    } catch (RuntimeException e) {
      log.error("모바일 기기 등록 삭제에 실패했습니다. userId={}", userId, e);
    }
  }

  private boolean tryAdvance(Long userId) {
    try {
      sessionEpoch.advance(userId);
      return true;
    } catch (RuntimeException e) {
      log.error("세션 세대 갱신에 실패했습니다. userId={}", userId, e);
      return false;
    }
  }
}
