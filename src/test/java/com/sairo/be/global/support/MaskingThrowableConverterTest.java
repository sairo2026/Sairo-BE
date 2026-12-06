package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.Test;

class MaskingThrowableConverterTest {

  private static String render(Throwable error) {
    LoggerContext context = new LoggerContext();
    MaskingThrowableConverter converter = new MaskingThrowableConverter();
    converter.setContext(context);
    converter.start();
    LoggingEvent event =
        new LoggingEvent(
            MaskingThrowableConverterTest.class.getName(),
            context.getLogger("test"),
            Level.ERROR,
            "처리 실패",
            error,
            null);
    return converter.convert(event);
  }

  @Test
  void 예외_메시지와_원인의_이메일_휴대폰_비밀값을_가린다() {
    String rendered =
        render(
            new IllegalStateException(
                "Key (email)=(agent@example.com) already exists",
                new IllegalArgumentException(
                    "phone=010-1234-5678 token=abcdef123456 secret=s3cr3tvalue")));

    assertThat(rendered)
        .contains("IllegalStateException")
        .contains("IllegalArgumentException")
        .contains("at com.sairo.be.global.support.MaskingThrowableConverterTest")
        .contains("a***@example.com")
        .contains("***5678")
        .contains("token=***")
        .contains("secret=***");
    assertThat(rendered)
        .doesNotContain("agent@example.com")
        .doesNotContain("010-1234-5678")
        .doesNotContain("abcdef123456")
        .doesNotContain("s3cr3tvalue");
  }

  @Test
  void 예외가_없으면_아무것도_쓰지_않는다() {
    assertThat(render(null)).isEmpty();
  }
}
