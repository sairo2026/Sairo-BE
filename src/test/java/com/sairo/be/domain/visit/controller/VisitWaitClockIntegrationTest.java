package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockProbe;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;

@IntegrationTest
@Import(VisitWaitClockIntegrationTest.ShiftedClockConfig.class)
class VisitWaitClockIntegrationTest extends VisitOutcomeTestBase {

  static final class ShiftedClock extends Clock {

    private volatile Duration offset = Duration.ZERO;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.now().plus(offset);
    }
  }

  @TestConfiguration
  static class ShiftedClockConfig {

    @Bean
    @Primary
    ShiftedClock shiftedClock() {
      return new ShiftedClock();
    }
  }

  @Autowired private ShiftedClock clock;
  @Autowired private OfficeMembershipLock officeLock;
  @Autowired private PlatformTransactionManager transactionManager;

  private LockProbe probe;

  @BeforeEach
  void setUpProbe() {
    clock.offset = Duration.ZERO;
    probe = new LockProbe(jdbcTemplate, transactionManager);
  }

  @AfterEach
  void restoreClock() {
    clock.offset = Duration.ZERO;
  }

  private void pass(Instant target) {
    clock.offset = Duration.between(Instant.now(), target).plusSeconds(60);
  }

  @Test
  void 신청이_기다리는_사이_시작_시각이_지나면_받지_않는다() throws Exception {
    RequestFixture f = requestFixture();

    probe
        .waiting(
            () -> officeLock.lockExclusive(f.owner().office().getId()),
            () ->
                mockMvc.perform(
                    jsonPostAs(requestUrl(f.coordinationId()), validBody(f), f.cookie())),
            () -> pass(at(visitDay(), "10:00")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[0].field").value("requestedStartAt"));

    assertThat(count("SELECT count(*) FROM visit_request")).isZero();
  }

  @Test
  void 고객_응답이_기다리는_사이_링크가_만료되면_받지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    String token = reissueCustomerToken(f.cookie(), f.coordinationId());
    long slots = count("SELECT count(*) FROM visit_customer_time_slot");
    Instant expiry =
        jdbcTemplate
            .queryForObject(
                "SELECT max(expires_at) FROM visit_customer_link", java.sql.Timestamp.class)
            .toInstant();

    ResultActions submitted =
        probe.waiting(
            () -> probe.lockRow("visit_coordination", f.coordinationId()),
            () ->
                mockMvc.perform(
                    jsonPostAs(
                        "/api/public/customer-visit-links/" + token + "/available-times",
                        "{\"timeSlots\":[{\"startsAt\":\""
                            + visitDay()
                            + "T11:00:00+09:00\",\"endsAt\":\""
                            + visitDay()
                            + "T12:00:00+09:00\"}],\"acknowledgedNoticeVersion\":\""
                            + NOTICE_VERSION
                            + "\","
                            + CONSENT_FIELD
                            + "}",
                        null)),
            () -> pass(expiry));

    assertError(submitted, ErrorCode.PUBLIC_LINK_EXPIRED);
    assertThat(count("SELECT count(*) FROM visit_customer_time_slot")).isEqualTo(slots);
  }
}
