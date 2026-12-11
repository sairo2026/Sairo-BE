package com.sairo.be.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.SessionTestSupport;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;

@IntegrationTest
@SuppressWarnings({"rawtypes", "unchecked"})
class MemberSessionRefresherIntegrationTest {

  private static final long USER_ID = 9301L;

  @Autowired private SessionRepository sessionRepository;
  @Autowired private MemberSessionRefresher refresher;

  @Test
  void 회원_세션만_새_권한으로_바꾸고_같은_사용자의_권한자_세션은_그대로_둔다() {
    SessionTestSupport sessions = new SessionTestSupport(sessionRepository);
    StaffPrincipal before = new StaffPrincipal(USER_ID, 9401L, 9001L, "박직원", StaffRole.AGENT);
    StaffPrincipal after = new StaffPrincipal(USER_ID, 9401L, 9001L, "박직원", StaffRole.DEPUTY);
    String memberSession = sessions.createMemberSession(before, Instant.now(), Instant.now());
    String grantSession =
        sessions.createGrantSession(
            new GrantPrincipal(USER_ID, 77L, GrantType.RETURN, 9001L), Instant.now());

    int refreshed = refresher.replacePrincipal(USER_ID, after);

    assertThat(refreshed).isEqualTo(1);
    assertThat(authentication(memberSession)).isInstanceOf(StaffAuthentication.class);
    assertThat(((StaffAuthentication) authentication(memberSession)).getPrincipal().role())
        .isEqualTo(StaffRole.DEPUTY);
    assertThat(authentication(grantSession)).isInstanceOf(GrantAuthentication.class);
  }

  private Object authentication(String sessionId) {
    Session stored = (Session) sessionRepository.findById(sessionId);
    SecurityContext context =
        (SecurityContext)
            stored.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
    return context.getAuthentication();
  }
}
