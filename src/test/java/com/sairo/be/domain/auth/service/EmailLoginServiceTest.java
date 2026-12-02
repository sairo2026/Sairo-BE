package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.web.ClientRequestInfo;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class EmailLoginServiceTest {

  @Test
  void 사용자_잠금_뒤_최신_비밀번호를_검사하고_동일한_구간에서_세션을_발급한다() {
    var users = mock(AppUserRepository.class);
    var hasher = mock(PasswordHasher.class);
    var principalFactory = mock(MemberPrincipalFactory.class);
    var lock = mock(AdvisoryLock.class);
    var user = mock(AppUser.class);
    String email = "agent@example.com";
    var principal = new StaffPrincipal(42L, null, null, "시험 사용자", null);
    when(users.findIdByEmail(email)).thenReturn(Optional.of(42L));
    when(users.findById(42L)).thenReturn(Optional.of(user));
    when(user.getId()).thenReturn(42L);
    when(user.isActive()).thenReturn(true);
    when(user.getEmail()).thenReturn(email);
    when(user.hasEmailLogin()).thenReturn(true);
    when(user.getPasswordHash()).thenReturn("fixture-hash");
    when(hasher.matches("fixture-password", "fixture-hash")).thenReturn(true);
    when(principalFactory.create(user)).thenReturn(principal);
    var service =
        new EmailLoginService(
            users,
            hasher,
            mock(RequestRateLimiter.class),
            mock(LoginHistoryService.class),
            principalFactory,
            mock(PasswordAttemptGuard.class),
            lock);
    var issued = new AtomicReference<StaffPrincipal>();

    StaffPrincipal result =
        service.login(
            email,
            "fixture-password",
            new ClientRequestInfo("127.0.0.1", null),
            authenticated -> {
              var order = inOrder(users, hasher, lock);
              order.verify(users).findIdByEmail(email);
              order.verify(lock).lockForTransaction("password-reset:42");
              order.verify(users).findById(42L);
              order.verify(hasher).matches("fixture-password", "fixture-hash");
              order.verify(users).flush();
              issued.set(authenticated);
            });
    assertThat(result).isEqualTo(principal);
    assertThat(issued.get()).isEqualTo(principal);
  }
}
