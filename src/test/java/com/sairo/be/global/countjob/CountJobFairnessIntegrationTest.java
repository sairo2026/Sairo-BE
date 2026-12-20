package com.sairo.be.global.countjob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class CountJobFairnessIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private CountJobStore store;
  @Autowired private JdbcClient jdbcClient;

  private CountJobService service(long intervalSeconds, int hourlyBudget) {
    return new CountJobService(
        store,
        jdbcClient,
        Clock.systemUTC(),
        new SimpleMeterRegistry(),
        1,
        60_000,
        600,
        30,
        intervalSeconds,
        hourlyBudget);
  }

  private static StaffPrincipal principalOf(long officeId) {
    return new StaffPrincipal(1L, 1L, officeId, "시험", StaffRole.OWNER);
  }

  private static String reason(BusinessException e) {
    return String.valueOf(e.getDetails().get("reason"));
  }

  private static void awaitFinished(CountJobService jobs, StaffPrincipal who, String jobId)
      throws Exception {
    for (int i = 0; i < 300; i++) {
      if (jobs.get(who, CountJobKind.CUSTOMER, jobId).status() != CountJobStatus.RUNNING) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("작업이 끝나지 않았다");
  }

  @Test
  void 한_사무소가_오래_걸리는_작업을_반복해도_끝난_직후에는_다른_사무소가_접수에_성공한다() throws Exception {
    long officeA = newStaff(OfficeMembershipRole.OWNER).office().getId();
    long officeB = newStaff(OfficeMembershipRole.OWNER).office().getId();
    var a = principalOf(officeA);
    var b = principalOf(officeB);
    var jobs = service(1, 30);
    CountDownLatch started = new CountDownLatch(1);
    CountJobView first =
        jobs.start(
            a,
            CountJobKind.CUSTOMER,
            "A 조건 하나",
            (who, marker, timeout) -> {
              started.countDown();
              try {
                Thread.sleep(1_500);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return 1;
            });
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    assertThatThrownBy(() -> jobs.start(b, CountJobKind.CUSTOMER, "B 조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(reason(e)).isEqualTo("COUNT_JOB_BUSY"));
    awaitFinished(jobs, a, first.jobId());
    assertThatThrownBy(() -> jobs.start(a, CountJobKind.CUSTOMER, "A 조건 둘", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(reason(e)).isEqualTo("COUNT_JOB_INTERVAL");
              assertThat(((Number) e.getDetails().get("retryAfterSeconds")).longValue())
                  .isBetween(1L, 2L);
            });
    CountJobView second = jobs.start(b, CountJobKind.CUSTOMER, "B 조건", (w, m, t) -> 7);
    awaitFinished(jobs, b, second.jobId());
    assertThat(jobs.get(b, CountJobKind.CUSTOMER, second.jobId()).status())
        .isEqualTo(CountJobStatus.SUCCEEDED);
  }

  @Test
  void 사무소의_시간당_접수_예산을_넘으면_예산_사유와_남은_초로_429를_낸다() throws Exception {
    long officeId = newStaff(OfficeMembershipRole.OWNER).office().getId();
    var who = principalOf(officeId);
    var jobs = service(0, 2);
    for (int i = 0; i < 2; i++) {
      CountJobView view = jobs.start(who, CountJobKind.CUSTOMER, "예산 조건 " + i, (w, m, t) -> 1);
      awaitFinished(jobs, who, view.jobId());
    }
    assertThatThrownBy(() -> jobs.start(who, CountJobKind.CUSTOMER, "예산 조건 셋", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(reason(e)).isEqualTo("COUNT_JOB_BUDGET");
              assertThat(((Number) e.getDetails().get("retryAfterSeconds")).longValue())
                  .isBetween(1L, 3_600L);
            });
    long other = newStaff(OfficeMembershipRole.OWNER).office().getId();
    CountJobView view =
        jobs.start(principalOf(other), CountJobKind.CUSTOMER, "다른 사무소", (w, m, t) -> 1);
    awaitFinished(jobs, principalOf(other), view.jobId());
    assertThat(jobs.get(principalOf(other), CountJobKind.CUSTOMER, view.jobId()).status())
        .isEqualTo(CountJobStatus.SUCCEEDED);
  }

  @Test
  void 간격_대기_초는_짧은_작업이면_간격_이하이고_긴_작업이면_실행_시간_근처이다() throws Exception {
    long officeId = newStaff(OfficeMembershipRole.OWNER).office().getId();
    var who = principalOf(officeId);
    var jobs = service(3, 30);
    CountJobView quick = jobs.start(who, CountJobKind.CUSTOMER, "짧은 조건", (w, m, t) -> 1);
    awaitFinished(jobs, who, quick.jobId());
    assertThatThrownBy(() -> jobs.start(who, CountJobKind.CUSTOMER, "다음 조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(reason(e)).isEqualTo("COUNT_JOB_INTERVAL");
              assertThat(((Number) e.getDetails().get("retryAfterSeconds")).longValue())
                  .isBetween(1L, 3L);
            });
    long other = newStaff(OfficeMembershipRole.OWNER).office().getId();
    var slowWho = principalOf(other);
    CountJobView slow =
        jobs.start(
            slowWho,
            CountJobKind.CUSTOMER,
            "긴 조건",
            (w, m, t) -> {
              try {
                Thread.sleep(4_200);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return 1;
            });
    awaitFinished(jobs, slowWho, slow.jobId());
    assertThatThrownBy(() -> jobs.start(slowWho, CountJobKind.CUSTOMER, "다음 긴 조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(reason(e)).isEqualTo("COUNT_JOB_INTERVAL");
              assertThat(((Number) e.getDetails().get("retryAfterSeconds")).longValue())
                  .isBetween(3L, 4L);
            });
  }
}
