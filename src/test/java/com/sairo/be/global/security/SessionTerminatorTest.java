package com.sairo.be.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.port.AppLoginCodePurge;
import com.sairo.be.global.port.MemberDevicePurge;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;

@SuppressWarnings({"rawtypes", "unchecked"})
class SessionTerminatorTest {

  private final FindByIndexNameSessionRepository sessions =
      mock(FindByIndexNameSessionRepository.class);
  private final MemberDevicePurge devicePurge = mock(MemberDevicePurge.class);
  private final AppLoginCodePurge codePurge = mock(AppLoginCodePurge.class);
  private final SessionTerminator terminator =
      new SessionTerminator(sessions, devicePurge, codePurge);

  @Test
  void 세션을_모두_지우고_기기_등록도_지운다() {
    when(sessions.findByPrincipalName("7"))
        .thenReturn(Map.of("a", mock(Session.class), "b", mock(Session.class)));

    assertThat(terminator.terminateAll(7L)).isEqualTo(2);

    verify(sessions).deleteById("a");
    verify(sessions).deleteById("b");
    verify(devicePurge).purgeAll(7L);
    verify(codePurge).purgeAll(7L);
  }

  @Test
  void 기기_삭제가_실패해도_앱_로그인_코드는_지운다() {
    when(sessions.findByPrincipalName("7")).thenReturn(Map.of());
    doThrow(new IllegalStateException("권한 없음")).when(devicePurge).purgeAll(7L);

    terminator.terminateAll(7L);

    verify(codePurge).purgeAll(7L);
  }

  @Test
  void 코드_삭제가_실패해도_예외를_던지지_않는다() {
    when(sessions.findByPrincipalName("7")).thenReturn(Map.of());
    doThrow(new IllegalStateException("저장소 장애")).when(codePurge).purgeAll(7L);

    assertThat(terminator.terminateAll(7L)).isZero();

    verify(devicePurge).purgeAll(7L);
  }

  @Test
  void 기기_삭제가_실패해도_세션_종료는_끝까지_진행하고_예외를_밖으로_던지지_않는다() {
    when(sessions.findByPrincipalName("7")).thenReturn(Map.of("a", mock(Session.class)));
    doThrow(new IllegalStateException("권한 없음")).when(devicePurge).purgeAll(7L);

    assertThat(terminator.terminateAll(7L)).isEqualTo(1);

    verify(sessions).deleteById("a");
  }
}
