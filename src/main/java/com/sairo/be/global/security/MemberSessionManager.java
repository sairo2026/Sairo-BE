package com.sairo.be.global.security;

import com.sairo.be.global.port.MemberDevicePurge;
import com.sairo.be.global.support.HmacSupport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class MemberSessionManager {

  private static final Logger log = LoggerFactory.getLogger(MemberSessionManager.class);

  private final SessionIssuer sessionIssuer;
  private final MemberDevicePurge devicePurge;
  private final SecurityContextRepository securityContextRepository =
      new HttpSessionSecurityContextRepository();

  public MemberSessionManager(SessionIssuer sessionIssuer, MemberDevicePurge devicePurge) {
    this.sessionIssuer = sessionIssuer;
    this.devicePurge = devicePurge;
  }

  public HttpSession begin(
      HttpServletRequest request, HttpServletResponse response, StaffPrincipal principal) {
    String previous = request.getRequestedSessionId();
    HttpSession session = sessionIssuer.issue(request, SessionKind.MEMBER);
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(new StaffAuthentication(principal));
    SecurityContextHolder.setContext(context);
    securityContextRepository.saveContext(context, request, response);
    Object csrfToken = request.getAttribute(CsrfToken.class.getName());
    if (csrfToken instanceof CsrfToken token) {
      token.getToken();
    }
    if (previous != null && !previous.isBlank()) {
      purge(
          () ->
              devicePurge.moveSession(
                  HmacSupport.sha256Hex(previous),
                  principal.userId(),
                  HmacSupport.sha256Hex(session.getId())));
    }
    return session;
  }

  public void end(HttpServletRequest request) {
    HttpSession session = request.getSession(false);
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (session != null) {
      String sessionId = session.getId();
      session.invalidate();
      if (authentication != null
          && authentication.getPrincipal() instanceof StaffPrincipal principal) {
        purge(
            () ->
                devicePurge.purgeForSession(principal.userId(), HmacSupport.sha256Hex(sessionId)));
      }
    }
    SecurityContextHolder.clearContext();
  }

  private static void purge(Runnable work) {
    try {
      work.run();
    } catch (RuntimeException e) {
      log.error("로그인이 바뀐 기기 정리 실패 유형={}", e.getClass().getSimpleName());
    }
  }
}
