package com.sairo.be.global.security;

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

  public SessionTerminator(
      FindByIndexNameSessionRepository<?> sessionRepository, MemberDevicePurge devicePurge) {
    this.sessionRepository = sessionRepository;
    this.devicePurge = devicePurge;
  }

  public int terminateAll(Long userId) {
    var sessions = sessionRepository.findByPrincipalName(String.valueOf(userId));
    sessions.keySet().forEach(sessionRepository::deleteById);
    try {
      devicePurge.purgeAll(userId);
    } catch (RuntimeException e) {
      log.error("모바일 기기 등록 삭제에 실패했습니다. userId={}", userId, e);
    }
    return sessions.size();
  }
}
