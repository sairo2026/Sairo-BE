package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class ClientBuildMetricsFilterTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ClientBuildMetricsFilter filter = new ClientBuildMetricsFilter(registry);

  @BeforeEach
  void signIn() {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("직원", "자격", "ROLE_AGENT"));
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  private void call(String uri, String header) throws Exception {
    var request = new MockHttpServletRequest("GET", uri);
    request.setRequestURI(uri);
    if (header != null) {
      request.addHeader(ClientBuildMetricsFilter.HEADER, header);
    }
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> {});
  }

  private double count(String build) {
    var counter = registry.find(ClientBuildMetricsFilter.METER).tag("build", build).counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void 헤더가_없거나_형식이_틀리면_none과_invalid로_센다() throws Exception {
    call("/api/customers", null);
    call("/api/customers", "../../etc");
    call("/api/customers", "ABCDEF12");
    assertThat(count("none")).isEqualTo(1);
    assertThat(count("invalid")).isEqualTo(2);
  }

  @Test
  void 올바른_식별자는_그대로_세고_개수는_상한을_넘지_않는다() throws Exception {
    call("/api/customers", "0a1b2c3d");
    call("/api/properties", "0a1b2c3d");
    assertThat(count("0a1b2c3d")).isEqualTo(2);
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS + 5; i++) {
      call("/api/customers", String.format("%08x", i + 100));
    }
    assertThat(count("other")).isGreaterThan(0);
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters().size())
        .isLessThanOrEqualTo(ClientBuildMetricsFilter.MAX_BUILDS + 1);
  }

  @Test
  void 인증되지_않았거나_익명인_요청은_세지_않아_자리를_채울_수_없다() throws Exception {
    SecurityContextHolder.clearContext();
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS + 5; i++) {
      call("/api/customers", String.format("%08x", i + 500));
    }
    SecurityContextHolder.getContext()
        .setAuthentication(
            new AnonymousAuthenticationToken(
                "키", "익명", java.util.List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS + 5; i++) {
      call("/api/customers", String.format("%08x", i + 900));
    }
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters()).isEmpty();
    signIn();
    call("/api/customers", "0a1b2c3d");
    assertThat(count("0a1b2c3d")).isEqualTo(1);
  }

  @Test
  void api가_아닌_경로는_세지_않는다() throws Exception {
    call("/actuator/health", "0a1b2c3d");
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters()).isEmpty();
  }

  @Test
  void 예열_요청은_warmup_라벨로_분리하고_슬롯을_쓰지_않는다() throws Exception {
    call("/api/customers", ClientBuildMetricsFilter.WARMUP_LABEL);
    call("/api/customers", ClientBuildMetricsFilter.WARMUP_LABEL);
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS; i++) {
      call("/api/customers", String.format("%08x", i + 2000));
    }
    assertThat(count("warmup")).isEqualTo(2);
    assertThat(count("other")).isZero();
  }

  @Test
  void 보고기는_값이_바뀐_경우의_요약_문장을_만든다() throws Exception {
    var reporter = new ClientBuildMetricsReporter(registry, "MEMBER");
    call("/api/customers", "0a1b2c3d");
    call("/api/customers", "warmup");
    registry
        .counter("sairo_count_job_finished", "kind", "customer", "status", "SUCCEEDED")
        .increment();
    assertThat(reporter.snapshot())
        .isEqualTo("slot[MEMBER] builds[0a1b2c3d=1,warmup=1] countJobs[customer/SUCCEEDED=1]");
  }

  @Test
  void 보고기는_예약_주석_없이_자체_스케줄러를_시작하고_멈출_수_있다() throws Exception {
    var reporter = new ClientBuildMetricsReporter(registry, "MEMBER");
    reporter.start();
    reporter.report();
    reporter.report();
    reporter.stop();
    assertThat(
            java.util.Arrays.stream(ClientBuildMetricsReporter.class.getDeclaredMethods())
                .anyMatch(
                    m ->
                        m.isAnnotationPresent(
                            org.springframework.scheduling.annotation.Scheduled.class)))
        .as("API 슬롯은 배치가 꺼져 예약 주석이 동작하지 않는다")
        .isFalse();
  }

  private static ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
      capture() {
    var appender =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    ((ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(ClientBuildMetricsReporter.class))
        .addAppender(appender);
    return appender;
  }

  private static void release(
      ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
    ((ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(ClientBuildMetricsReporter.class))
        .detachAppender(appender);
  }

  private static java.util.List<String> mine(
      ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender) {
    return new java.util.ArrayList<>(appender.list)
        .stream()
            .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
            .filter(message -> message.contains("slot[OPERATOR]") && message.contains("7e57ab1e="))
            .toList();
  }

  @Test
  void 짧은_주기로_돌리면_값이_바뀔_때만_슬롯_역할이_든_한_줄을_내고_멈춘_뒤에는_내지_않는다() throws Exception {
    var appender = capture();
    var reporter =
        new ClientBuildMetricsReporter(registry, "OPERATOR", java.time.Duration.ofMillis(100));
    try {
      call("/api/customers", "7e57ab1e");
      reporter.start();
      org.awaitility.Awaitility.await()
          .atMost(java.time.Duration.ofSeconds(5))
          .until(() -> mine(appender).size() >= 1);
      Thread.sleep(500);
      assertThat(mine(appender)).as("값이 그대로면 다시 내지 않는다").hasSize(1);
      assertThat(mine(appender).get(0)).contains("slot[OPERATOR]", "7e57ab1e=1");

      call("/api/customers", "7e57ab1e");
      org.awaitility.Awaitility.await()
          .atMost(java.time.Duration.ofSeconds(5))
          .until(() -> mine(appender).size() >= 2);
      assertThat(mine(appender).get(1)).contains("7e57ab1e=2");

      reporter.stop();
      int afterStop = mine(appender).size();
      call("/api/customers", "7e57ab1e");
      Thread.sleep(600);
      assertThat(mine(appender)).as("멈춘 뒤에는 다시 내지 않는다").hasSize(afterStop);
    } finally {
      reporter.stop();
      release(appender);
    }
  }

  @Test
  void 슬롯_역할은_알려진_값만_싣고_모르는_값은_OTHER로_가린다() {
    assertThat(new ClientBuildMetricsReporter(registry, " member ").snapshot())
        .startsWith("slot[MEMBER]");
    assertThat(new ClientBuildMetricsReporter(registry, "x@y.z").snapshot())
        .startsWith("slot[OTHER]");
    assertThat(new ClientBuildMetricsReporter(registry, null).snapshot()).startsWith("slot[OTHER]");
  }

  @Test
  void 배치가_꺼진_설정에서도_보고기가_만들어지고_시작되며_종료하면_멈춘다() {
    new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withPropertyValues("sairo.batch.enabled=false", "sairo.db.runtime-mode=MEMBER")
        .withBean(io.micrometer.core.instrument.MeterRegistry.class, () -> registry)
        .withUserConfiguration(ClientBuildMetricsReporter.class)
        .run(
            context -> {
              var reporter = context.getBean(ClientBuildMetricsReporter.class);
              assertThat(reporter.started()).isTrue();
              context.getSourceApplicationContext().close();
              assertThat(reporter.started()).isFalse();
            });
  }
}
