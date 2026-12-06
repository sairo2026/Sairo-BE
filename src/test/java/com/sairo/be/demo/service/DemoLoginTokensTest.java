package com.sairo.be.demo.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.demo.support.DemoTestTokens;
import org.junit.jupiter.api.Test;

class DemoLoginTokensTest {

  private final String ownerToken = DemoTestTokens.random();
  private final String opsToken = DemoTestTokens.random();

  @Test
  void 설정이_없으면_꺼진_상태이고_어떤_토큰도_통과하지_않는다() {
    DemoLoginTokens tokens = DemoLoginTokens.parse("");

    assertThat(tokens.isConfigured()).isFalse();
    assertThat(tokens.verify("owner", ownerToken)).isEmpty();
    assertThat(DemoLoginTokens.parse(null).isConfigured()).isFalse();
  }

  @Test
  void 맞는_persona와_토큰만_통과한다() {
    DemoLoginTokens tokens = DemoLoginTokens.parse("owner=" + ownerToken + ", ops=" + opsToken);

    assertThat(tokens.isConfigured()).isTrue();
    assertThat(tokens.verify("owner", ownerToken)).contains(DemoPersona.OWNER);
    assertThat(tokens.verify("ops", opsToken)).contains(DemoPersona.OPS);
  }

  @Test
  void 틀린_토큰_다른_persona의_토큰_빈_토큰은_거부한다() {
    DemoLoginTokens tokens = DemoLoginTokens.parse("owner=" + ownerToken + ";ops=" + opsToken);

    assertThat(tokens.verify("owner", DemoTestTokens.random())).isEmpty();
    assertThat(tokens.verify("owner", opsToken)).isEmpty();
    assertThat(tokens.verify("owner", null)).isEmpty();
    assertThat(tokens.verify("owner", "")).isEmpty();
    assertThat(tokens.verify("agent", ownerToken)).isEmpty();
    assertThat(tokens.verify("nobody", ownerToken)).isEmpty();
    assertThat(tokens.verify(null, ownerToken)).isEmpty();
  }

  @Test
  void 짧은_토큰_모르는_persona_잘못된_형식_중복은_기동을_막는다() {
    assertThatThrownBy(() -> DemoLoginTokens.parse("owner=short"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> DemoLoginTokens.parse("nobody=" + ownerToken))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> DemoLoginTokens.parse(ownerToken))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> DemoLoginTokens.parse("owner=" + ownerToken + ",owner=" + opsToken))
        .isInstanceOf(IllegalStateException.class);
  }
}
