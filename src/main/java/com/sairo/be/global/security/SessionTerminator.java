package com.sairo.be.global.security;

import com.sairo.be.global.port.MemberDevicePurge;
import org.springframework.context.annotation.Profile;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.stereotype.Component;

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
    devicePurge.purgeAll(userId);
    return sessions.size();
  }
}
