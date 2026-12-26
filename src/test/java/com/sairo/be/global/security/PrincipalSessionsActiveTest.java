package com.sairo.be.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;

@SuppressWarnings({"rawtypes", "unchecked"})
class PrincipalSessionsActiveTest {

  private final FindByIndexNameSessionRepository repository =
      mock(FindByIndexNameSessionRepository.class);
  private final PrincipalSessions sessions = new PrincipalSessions(repository);

  @Test
  void 저장소에_있는_세션만_유효하다() {
    when(repository.findById("live")).thenReturn(mock(Session.class));
    when(repository.findById("gone")).thenReturn(null);

    assertThat(sessions.isActive("live")).isTrue();
    assertThat(sessions.isActive("gone")).isFalse();
    assertThat(sessions.isActive(null)).isFalse();
  }
}
