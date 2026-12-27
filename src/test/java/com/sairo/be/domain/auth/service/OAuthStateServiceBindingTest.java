package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.repository.OAuthStateRepository;
import com.sairo.be.domain.auth.service.OAuthStateService.AppBinding;
import com.sairo.be.global.support.TokenGenerator;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OAuthStateServiceBindingTest {

  private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
  private static final AppBinding BINDING = new AppBinding("sairo-test://auth/kakao", CHALLENGE);

  private final OAuthStateRepository repository = mock(OAuthStateRepository.class);
  private final TokenGenerator tokens = mock(TokenGenerator.class);
  private final OAuthStateService service = new OAuthStateService(repository, tokens);

  private String storedAppValue() {
    when(tokens.randomToken()).thenReturn("state-1");
    service.issueApp("session-1", BINDING);
    ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
    verify(repository)
        .save(eq("app.state-1"), value.capture(), eq(OAuthStateService.STATE_TIME_TO_LIVE));
    return value.getValue();
  }

  @Test
  void 앱_상태는_세션_복귀_주소_챌린지를_한_값에_묶는다() {
    assertThat(storedAppValue()).isEqualTo("app\nsession-1\nsairo-test://auth/kakao\n" + CHALLENGE);
  }

  @Test
  void 웹_상태_값은_이전처럼_세션_ID_그대로다() {
    when(tokens.randomToken()).thenReturn("state-2");

    assertThat(service.issue("session-2")).isEqualTo("state-2");

    verify(repository).save("state-2", "session-2", OAuthStateService.STATE_TIME_TO_LIVE);
  }

  @Test
  void 앱_상태는_같은_세션에서만_맥락과_함께_소비된다() {
    String value = storedAppValue();
    when(repository.consume("app.state-1")).thenReturn(Optional.of(value));

    assertThat(service.consumeApp("session-1", "app.state-1")).contains(BINDING);
  }

  @Test
  void 다른_세션이_앱_상태를_쓰면_거절한다() {
    String value = storedAppValue();
    when(repository.consume("app.state-1")).thenReturn(Optional.of(value));

    assertThat(service.consumeApp("session-other", "app.state-1")).isEmpty();
  }

  @Test
  void 웹_상태_값은_앱_소비에서_거절되고_앱_상태는_웹_소비에서_거절된다() {
    when(repository.consume("web")).thenReturn(Optional.of("session-1"));
    assertThat(service.consumeApp("session-1", "web")).isEmpty();

    String value = storedAppValue();
    when(repository.consume("app")).thenReturn(Optional.of(value));
    assertThat(service.consume("session-1", "app")).isFalse();
  }

  @Test
  void 앱_상태_여부는_저장소를_읽지_않고_형식만_본다() {
    assertThat(service.isAppState("app.abc")).isTrue();
    assertThat(service.isAppState("abc")).isFalse();
    assertThat(service.isAppState("app")).isFalse();
    assertThat(service.isAppState("Xapp.abc")).isFalse();
    assertThat(service.isAppState(null)).isFalse();
    assertThat(service.isAppState(" ")).isFalse();
    verifyNoInteractions(repository);
  }

  @Test
  void 발급한_앱_상태는_앱_형식이고_웹_상태는_앱_형식이_아니다() {
    when(tokens.randomToken()).thenReturn("tok");

    assertThat(service.issueApp("session-1", BINDING)).isEqualTo("app.tok");
    assertThat(service.isAppState(service.issue("session-2"))).isFalse();
  }

  @Test
  void 세션이나_상태가_비어_있으면_앱_소비는_저장소를_건드리지_않는다() {
    assertThat(service.consumeApp(null, "state")).isEmpty();
    assertThat(service.consumeApp("session", null)).isEmpty();
    assertThat(service.consumeApp("session", " ")).isEmpty();

    verify(repository, org.mockito.Mockito.never()).consume(anyString());
  }

  @Test
  void 값이_깨진_앱_상태는_거절한다() {
    when(repository.consume("broken")).thenReturn(Optional.of("app\nsession-1\nonly-two"));

    assertThat(service.consumeApp("session-1", "broken")).isEmpty();
  }
}
