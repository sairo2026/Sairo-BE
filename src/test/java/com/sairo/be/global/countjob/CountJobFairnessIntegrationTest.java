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
  @Autowired private org.springframework.data.redis.core.StringRedisTemplate redis;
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

  private void awaitFinished(CountJobService jobs, StaffPrincipal who, String jobId)
      throws Exception {
    for (int i = 0; i < 300; i++) {
      if (jobs.get(who, CountJobKind.CUSTOMER, jobId).status() != CountJobStatus.RUNNING
          && store.laneOwner(CountJobKind.CUSTOMER, who.officeId()).isEmpty()) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("작업과 자리 반납이 끝나지 않았다");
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
                Thread.sleep(5_200);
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
              // 제품의 한도를 푼 것이 아니라 시험 시간 변동을 흡수하기 위한 범위다.
              assertThat(((Number) e.getDetails().get("retryAfterSeconds")).longValue())
                  .isBetween(3L, 6L);
            });
  }

  @Test
  void 예산_키에_만료가_빠져_있어도_다음_접수가_만료를_다시_걸고_만료_뒤_환원은_음수_키를_만들지_않는다() {
    long officeId = newStaff(OfficeMembershipRole.OWNER).office().getId();
    String key = "sairo:count-job:budget:" + officeId;
    redis.opsForValue().set(key, "29");
    assertThat(redis.getExpire(key)).as("만료가 빠진 키").isLessThan(0L);
    assertThat(store.consumeBudget(officeId, java.time.Duration.ofHours(1))).isEqualTo(30L);
    assertThat(redis.getExpire(key)).as("접수가 만료를 복구해야 한다").isPositive();
    assertThat(store.consumeBudget(officeId, java.time.Duration.ofHours(1))).isEqualTo(31L);
    redis.delete(key);
    store.refundBudget(officeId);
    assertThat(redis.hasKey(key)).as("만료된 키에 환원해도 -1 키가 생기지 않는다").isFalse();
    store.consumeBudget(officeId, java.time.Duration.ofHours(1));
    store.refundBudget(officeId);
    store.refundBudget(officeId);
    assertThat(redis.opsForValue().get(key)).isEqualTo("0");
  }
}
