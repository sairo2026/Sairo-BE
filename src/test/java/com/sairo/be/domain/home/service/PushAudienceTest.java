package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class PushAudienceTest {

  private static void with(
      Map<String, Object> environment, Consumer<AssertableApplicationContext> check) {
    new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("server", environment)))
        .withUserConfiguration(PushAudience.class)
        .run(check::accept);
  }

  private static Map<String, Object> values(String audience, String offices) {
    return Map.of("SAIRO_PUSH_AUDIENCE", audience, "SAIRO_PUSH_OFFICE_IDS", offices);
  }

  @Test
  void 값이_없거나_비었으면_아무에게도_보내지_않는다() {
    for (Map<String, Object> environment :
        List.of(Map.<String, Object>of(), values("", ""), values("LISTED", " "))) {
      with(
          environment,
          context -> {
            PushAudience audience = context.getBean(PushAudience.class);
            assertThat(audience.nobody()).isTrue();
            assertThat(audience.includes(1L)).isFalse();
            assertThat(audience.includes(null)).isFalse();
          });
    }
  }

  @Test
  void 목록이면_적은_사무소만_모두면_누구나_든다() {
    with(
        values("LISTED", "12, 7"),
        context -> {
          PushAudience audience = context.getBean(PushAudience.class);
          assertThat(audience.offices()).containsExactly(7L, 12L);
          assertThat(audience.includes(7L)).isTrue();
          assertThat(audience.includes(8L)).isFalse();
          assertThat(audience.includes(null)).isFalse();
          assertThat(audience.nobody()).isFalse();
        });
    with(
        values("ALL", ""),
        context -> {
          PushAudience audience = context.getBean(PushAudience.class);
          assertThat(audience.everyone()).isTrue();
          assertThat(audience.nobody()).isFalse();
          assertThat(audience.includes(null)).isTrue();
        });
  }

  @Test
  void 형식이_틀리면_서버가_뜨지_않고_값을_오류에_남기지_않는다() {
    for (Map<String, Object> environment :
        List.of(
            values("all", ""),
            values("EVERYONE", "7"),
            values("LISTED", "7,"),
            values("LISTED", "7,,8"),
            values("LISTED", "0"),
            values("LISTED", "-7"),
            values("LISTED", "7;8"),
            values("LISTED", "seven"),
            values("ALL", "seven"),
            values("LISTED", "9".repeat(19)))) {
      with(
          environment,
          context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("SAIRO_PUSH_")
                .hasMessageNotContaining("seven");
          });
    }
  }

  @Test
  void 범위가_바뀌면_새로_켠_것으로_본다() {
    List<String> names =
        List.of(
            new PushAudience("ALL", "").feedName(),
            new PushAudience("LISTED", "7").feedName(),
            new PushAudience("LISTED", "7,12").feedName());
    assertThat(names).doesNotHaveDuplicates().allMatch(name -> name.length() <= 20);
    assertThat(new PushAudience("LISTED", "12,7").feedName()).isEqualTo(names.getLast());
  }
}
