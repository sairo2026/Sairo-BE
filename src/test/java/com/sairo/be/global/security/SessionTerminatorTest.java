package com.sairo.be.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.port.AppLoginCodePurge;
import com.sairo.be.global.port.MemberDevicePurge;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;

@SuppressWarnings({"rawtypes", "unchecked"})
class SessionTerminatorTest {

  private final FindByIndexNameSessionRepository sessions =
      mock(FindByIndexNameSessionRepository.class);
  private final MemberDevicePurge devicePurge = mock(MemberDevicePurge.class);
  private final AppLoginCodePurge codePurge = mock(AppLoginCodePurge.class);
  private final SessionEpoch epoch = mock(SessionEpoch.class);
  private final SessionTerminator terminator =
      new SessionTerminator(sessions, devicePurge, codePurge, epoch);

  @Test
  void 세션_세대를_먼저_올린_뒤_세션과_기기와_코드를_지운다() {
    Session session = mock(Session.class);
    when(sessions.findByPrincipalName("7")).thenReturn(Map.of("a", session));

    terminator.terminateAll(7L);

    InOrder order = inOrder(epoch, sessions, devicePurge, codePurge);
    order.verify(epoch).advance(7L);
    order.verify(sessions).deleteById("a");
    order.verify(devicePurge).purgeAll(7L);
    order.verify(codePurge).purgeAll(7L);
  }

  @Test
  void 세션_세대_갱신이_끝내_실패하면_세션과_기기와_코드는_지우되_오류로_알린다() {
    when(sessions.findByPrincipalName("7")).thenReturn(Map.of("a", mock(Session.class)));
    doThrow(new IllegalStateException("저장소 장애")).when(epoch).advance(7L);

    assertThatThrownBy(() -> terminator.terminateAll(7L)).isInstanceOf(IllegalStateException.class);

    verify(sessions).deleteById("a");
    verify(devicePurge).purgeAll(7L);
    verify(codePurge).purgeAll(7L);
    verify(epoch, times(2)).advance(7L);
  }

  @Test
  void 세션_세대_갱신이_처음만_실패하면_삭제_뒤_다시_올리고_정상으로_끝낸다() {
    when(sessions.findByPrincipalName("7")).thenReturn(Map.of("a", mock(Session.class)));
    doThrow(new IllegalStateException("일시 장애")).doNothing().when(epoch).advance(7L);

    assertThat(terminator.terminateAll(7L)).isEqualTo(1);

    InOrder order = inOrder(epoch, sessions);
    order.verify(epoch).advance(7L);
    order.verify(sessions).deleteById("a");
    order.verify(epoch).advance(7L);
  }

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
