package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sairo.be.global.port.KakaoOAuthPort;
import com.sairo.be.global.support.LogMasking;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpSession;

class KakaoAuthorizationServiceLogTest {

  private final KakaoOAuthPort port = mock(KakaoOAuthPort.class);
  private final OAuthStateService stateService = mock(OAuthStateService.class);
  private final KakaoAuthorizationService service =
      new KakaoAuthorizationService(port, stateService);
  private final Logger logger = (Logger) LoggerFactory.getLogger(KakaoAuthorizationService.class);
  private ListAppender<ILoggingEvent> appender;

  @BeforeEach
  void attachAppender() {
    appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    logger.setLevel(Level.WARN);
  }

  @AfterEach
  void detachAppender() {
    logger.detachAppender(appender);
  }

  private String loggedMessage() {
    assertThat(appender.list).hasSize(1);
    return appender.list.get(0).getFormattedMessage();
  }

  @Test
  void 콜백_error_값의_줄바꿈과_제어_문자는_로그에서_제거된다() {
    when(stateService.consume(any(), any())).thenReturn(false);
    String forged = "access_denied\r\n2026-01-01 INFO forged line\u0000\u0007\u0085  end";

    Optional<String> result =
        service.resolveProviderKey(
            new MockHttpSession(), KakaoAuthFlow.LOGIN, "code", "state", forged);

    assertThat(result).isEmpty();
    String message = loggedMessage();
    assertThat(message).doesNotContain("\r", "\n", "\u0000", "\u0007", "\u0085", " ", " ");
    assertThat(message).contains("access_denied2026-01-01 INFO forged lineend");
    verifyNoInteractions(port);
  }

  @Test
  void 콜백_error_값이_길면_잘라서_기록한다() {
    when(stateService.consume(any(), any())).thenReturn(false);

    service.resolveProviderKey(
        new MockHttpSession(), KakaoAuthFlow.LOGIN, "code", "state", "e".repeat(5_000));

    String message = loggedMessage();
    assertThat(message).contains("e".repeat(100) + "...");
    assertThat(message).doesNotContain("e".repeat(101));
  }

  @Test
  void error가_없으면_null_그대로_기록한다() {
    when(stateService.consume(any(), any())).thenReturn(false);

    service.resolveProviderKey(new MockHttpSession(), KakaoAuthFlow.LOGIN, null, "state", null);

    assertThat(loggedMessage()).contains("error=null");
  }

  @Test
  void 방향_제어와_제로폭_문자도_로그에서_제거한다() {
    when(stateService.consume(any(), any())).thenReturn(false);
    String hidden =
        "ok\u200B\u200C\u200D\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2060\u2066\u2067\u2068\u2069\uFEFFend";

    service.resolveProviderKey(new MockHttpSession(), KakaoAuthFlow.LOGIN, "code", "state", hidden);

    assertThat(loggedMessage()).contains("error=okend,");
  }

  @Test
  void 길이_제한은_서러게이트_쌍을_자르지_않는다() {
    String emoji = "\uD83D\uDE00";

    assertThat(LogMasking.sanitizeForLog("ab" + emoji + "cd", 3)).isEqualTo("ab...");
    assertThat(LogMasking.sanitizeForLog("ab" + emoji + "cd", 4)).isEqualTo("ab" + emoji + "...");
    assertThat(LogMasking.sanitizeForLog(emoji.repeat(3), 4)).isEqualTo(emoji + emoji + "...");
    assertThat(LogMasking.sanitizeForLog("abc", 3)).isEqualTo("abc");
    assertThat(LogMasking.sanitizeForLog(null, 3)).isNull();
  }
}
