package com.sairo.be.global.port;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PgClientKeysTest {

  @Test
  void 환경별_공개_키를_돌려준다() {
    PgClientKeys keys = new PgClientKeys(" test_ck_abc123 ", "live_ck_def-456");

    assertThat(keys.forEnvironment(PgEnvironment.TEST)).isEqualTo("test_ck_abc123");
    assertThat(keys.forEnvironment(PgEnvironment.LIVE)).isEqualTo("live_ck_def-456");
  }

  @Test
  void 비어_있거나_접두어가_맞지_않으면_null이다() {
    PgClientKeys keys = new PgClientKeys("live_ck_wrongSide", "test_sk_secretShouldNeverLeak");

    assertThat(keys.forEnvironment(PgEnvironment.TEST)).isNull();
    assertThat(keys.forEnvironment(PgEnvironment.LIVE)).isNull();
    assertThat(new PgClientKeys(null, "").forEnvironment(PgEnvironment.LIVE)).isNull();
  }

  @Test
  void 허용하지_않는_문자가_섞이면_null이다() {
    PgClientKeys keys = new PgClientKeys("test_ck_bad key", "live_ck_bad!key");

    assertThat(keys.forEnvironment(PgEnvironment.TEST)).isNull();
    assertThat(keys.forEnvironment(PgEnvironment.LIVE)).isNull();
  }
}
