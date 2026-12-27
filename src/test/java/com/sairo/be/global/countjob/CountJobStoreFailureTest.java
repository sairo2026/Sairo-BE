package com.sairo.be.global.countjob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

class CountJobStoreFailureTest {

  private final StaffPrincipal principal = new StaffPrincipal(1L, 1L, 7L, "시험", StaffRole.OWNER);
  private CountJobStore store;

  @BeforeEach
  void prepare() {
    store = mock(CountJobStore.class);
    when(store.recentResult(any(), anyLong(), anyString())).thenReturn(java.util.Optional.empty());
    when(store.acquireLane(any(), anyLong(), anyString(), any())).thenReturn(true);
    when(store.isRunning(anyString())).thenReturn(true);
    when(store.claimInterval(anyLong(), any())).thenReturn(true);
    when(store.load(anyString()))
        .thenReturn(
            java.util.Map.of(
                CountJobStore.STATUS,
                "RUNNING",
                CountJobStore.CREATED_AT,
                Long.toString(System.currentTimeMillis())));
    when(store.finish(anyString(), any(), anyLong(), any(), any(), any(), any())).thenReturn(true);
  }

  private CountJobService service(int concurrency, long intervalSeconds) {
    return service(concurrency, intervalSeconds, mock(JdbcClient.class));
  }

  private CountJobService service(int concurrency, long intervalSeconds, JdbcClient jdbcClient) {
    return new CountJobService(
        store,
        jdbcClient,
        Clock.systemUTC(),
        new SimpleMeterRegistry(),
        concurrency,
        60_000,
        600,
        30,
        intervalSeconds,
        30);
  }

  @Test
  @SuppressWarnings("unchecked")
  void cancellationRetriesWhenTheSameMarkerTemporarilyDisappears() throws Exception {
    String jobId = "629b8f81-c073-4135-8c89-6a1099bb1bf0";
    when(store.load(jobId))
        .thenReturn(
            Map.of(
                CountJobStore.OFFICE,
                Long.toString(principal.officeId()),
                CountJobStore.KIND,
                CountJobKind.CUSTOMER.key()));
    var jdbcClient = mock(JdbcClient.class);
    var statement = mock(JdbcClient.StatementSpec.class);
    JdbcClient.MappedQuerySpec<Boolean> query = mock(JdbcClient.MappedQuerySpec.class);
    when(jdbcClient.sql(anyString())).thenReturn(statement);
    when(statement.param("marker", "count-job:" + jobId)).thenReturn(statement);
    when(statement.query(ArgumentMatchers.<RowMapper<Boolean>>any())).thenReturn(query);
    AtomicInteger observations = new AtomicInteger();
    CountDownLatch markerReturned = new CountDownLatch(1);
    when(query.list())
        .thenAnswer(
            invocation -> {
              int observation = observations.getAndIncrement();
              if (observation == 2) {
                markerReturned.countDown();
              }
              return observation == 0 || observation == 2 ? List.of(true) : List.of();
            });
    var jobs = service(1, 0, jdbcClient);
    try {
      jobs.cancel(principal, CountJobKind.CUSTOMER, jobId);
      assertThat(markerReturned.await(10, TimeUnit.SECONDS)).isTrue();
      verify(statement, atLeast(3)).param("marker", "count-job:" + jobId);
    } finally {
      jobs.shutdown();
    }
  }

  private static void awaitTrue(java.util.function.BooleanSupplier condition) throws Exception {
    boolean reached = false;
    for (int i = 0; i < 100 && !reached; i++) {
      reached = condition.getAsBoolean();
      if (!reached) {
        Thread.sleep(50);
      }
    }
    assertThat(reached).isTrue();
  }

  private static long retryAfter(BusinessException e) {
    return ((Number) e.getDetails().get("retryAfterSeconds")).longValue();
  }

  @SuppressWarnings("unchecked")
  @Test
  void Redis가_끊기면_작업_접수는_즉시_실패하고_실행_자리를_붙잡지_않는다() {
    var redis = mock(StringRedisTemplate.class);
    ValueOperations<String, String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("끊김"));
    var broken =
        new CountJobService(
            new CountJobStore(redis),
            mock(JdbcClient.class),
            Clock.systemUTC(),
            new SimpleMeterRegistry(),
            1,
            60_000,
            600,
            30,
            3,
            30);
    for (int i = 0; i < 3; i++) {
      assertThatThrownBy(() -> broken.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
          .isInstanceOf(RedisConnectionFailureException.class);
    }
    verify(values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void 실행_자리를_반납하다_Redis가_실패해도_서버의_실행_허가는_돌아온다() throws Exception {
    doThrow(new RedisConnectionFailureException("끊김"))
        .when(store)
        .releaseLane(any(), anyLong(), anyString());
    var jobs = service(1, 0);
    CountDownLatch first = new CountDownLatch(1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "하나",
        (w, m, t) -> {
          first.countDown();
          return 1;
        });
    assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
    AtomicInteger ran = new AtomicInteger();
    awaitTrue(
        () -> {
          try {
            jobs.start(
                principal,
                CountJobKind.PROPERTY,
                "둘",
                (w, m, t) -> {
                  ran.incrementAndGet();
                  return 2;
                });
            return true;
          } catch (BusinessException e) {
            return false;
          }
        });
    awaitTrue(() -> ran.get() == 1);
  }

  @Test
  void 실패_상태를_기록하다_Redis가_실패해도_서버의_실행_허가는_돌아온다() throws Exception {
    when(store.finish(
            anyString(), eq(CountJobStatus.FAILED), anyLong(), any(), any(), any(), any()))
        .thenThrow(new RedisConnectionFailureException("끊김"));
    var jobs = service(1, 0);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "실패",
        (w, m, t) -> {
          throw new IllegalStateException("실패");
        });
    AtomicInteger ran = new AtomicInteger();
    awaitTrue(
        () -> {
          try {
            jobs.start(
                principal,
                CountJobKind.CUSTOMER,
                "다음",
                (w, m, t) -> {
                  ran.incrementAndGet();
                  return 1;
                });
            return true;
          } catch (BusinessException e) {
            return false;
          }
        });
    awaitTrue(() -> ran.get() == 1);
  }

  @Test
  void 허가가_모두_쓰이면_429이고_잡았던_사무소_자리는_바로_돌려준다() throws Exception {
    var jobs = service(1, 0);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "점유",
        (w, m, t) -> {
          started.countDown();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return 1;
        });
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    var other = new StaffPrincipal(2L, 2L, 8L, "다른", StaffRole.OWNER);
    assertThatThrownBy(() -> jobs.start(other, CountJobKind.CUSTOMER, "다른 조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(retryAfter(e)).isEqualTo(5);
            });
    verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(8L), anyString());
    release.countDown();
  }

  @Test
  void 같은_사무소가_간격_안에_다시_접수하면_429이고_자리를_돌려준다() {
    when(store.claimInterval(eq(7L), any())).thenReturn(false);
    when(store.intervalRemainingSeconds(7L)).thenReturn(-1L);
    var jobs = service(2, 3);
    assertThatThrownBy(() -> jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(retryAfter(e)).isEqualTo(5);
            });
    verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
    verify(store, never()).create(anyString(), any(), anyLong(), anyString(), anyLong(), any());
  }

  @Test
  void 접수에_성공하면_사무소_간격을_표시한다() throws Exception {
    var jobs = service(2, 3);
    CountDownLatch done = new CountDownLatch(1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "조건",
        (w, m, t) -> {
          done.countDown();
          return 1;
        });
    assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
    verify(store).claimInterval(7L, Duration.ofSeconds(3));
  }

  @Test
  void 질의_제한_시간_초과는_COUNT_TIMEOUT으로_기록한다() throws Exception {
    var jobs = service(1, 0);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "시간 초과",
        (w, m, t) -> {
          throw new DataAccessResourceFailureException(
              "취소됨", new SQLException("canceling statement", "57014"));
        });
    awaitTrue(
        () -> {
          try {
            verify(store)
                .finish(
                    anyString(),
                    eq(CountJobStatus.FAILED),
                    anyLong(),
                    any(),
                    any(),
                    eq("COUNT_TIMEOUT"),
                    any());
            return true;
          } catch (AssertionError e) {
            return false;
          }
        });
  }

  @Test
  void 이미_취소된_작업은_계산을_시작하지_않는다() throws Exception {
    when(store.isRunning(anyString())).thenReturn(false);
    var jobs = service(1, 0);
    AtomicInteger ran = new AtomicInteger();
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "취소됨",
        (w, m, t) -> {
          ran.incrementAndGet();
          return 1;
        });
    awaitTrue(
        () -> {
          try {
            verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
            return true;
          } catch (AssertionError e) {
            return false;
          }
        });
    assertThat(ran.get()).isZero();
  }

  @Test
  void 취소가_먼저_기록된_작업이_끝나면_결과를_재사용_대상으로_남기지_않는다() throws Exception {
    when(store.finish(
            anyString(), eq(CountJobStatus.SUCCEEDED), anyLong(), any(), any(), any(), any()))
        .thenReturn(false);
    var jobs = service(1, 0);
    CountDownLatch done = new CountDownLatch(1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "경쟁",
        (w, m, t) -> {
          done.countDown();
          return 5;
        });
    assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
    awaitTrue(
        () -> {
          try {
            verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
            return true;
          } catch (AssertionError e) {
            return false;
          }
        });
    verify(store, never()).rememberResult(any(), anyLong(), anyString(), anyString(), any());
  }

  @Test
  void 허가를_얻은_뒤_Redis가_끊기면_허가와_사무소_자리를_모두_돌려준다() {
    when(store.claimInterval(anyLong(), any()))
        .thenThrow(new RedisConnectionFailureException("끊김"));
    var jobs = service(1, 3);
    for (int i = 0; i < 3; i++) {
      assertThatThrownBy(() -> jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
          .isInstanceOf(RedisConnectionFailureException.class);
    }
    verify(store, org.mockito.Mockito.times(3))
        .releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
    org.mockito.Mockito.doReturn(true).when(store).claimInterval(anyLong(), any());
    assertThat(jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1)).isNotNull();
  }

  private static String reason(BusinessException e) {
    return String.valueOf(e.getDetails().get("reason"));
  }

  @Test
  void 사무소_시간당_예산을_넘으면_예산_사유로_429를_내고_예산과_허가와_자리를_돌려준다() {
    when(store.consumeBudget(eq(7L), any())).thenReturn(31L);
    when(store.budgetRemainingSeconds(7L)).thenReturn(1800L);
    var jobs = service(1, 3);
    assertThatThrownBy(() -> jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(reason(e)).isEqualTo("COUNT_JOB_BUDGET");
              assertThat(retryAfter(e)).isEqualTo(1800);
            });
    verify(store).refundBudget(7L);
    verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
    verify(store, never()).claimInterval(anyLong(), any());
    verify(store, never()).create(anyString(), any(), anyLong(), anyString(), anyLong(), any());
    when(store.consumeBudget(eq(7L), any())).thenReturn(1L);
    jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1);
  }

  @Test
  void 간격_안의_재접수는_간격_사유와_남은_초로_429를_내고_예산을_돌려준다() {
    when(store.consumeBudget(eq(7L), any())).thenReturn(1L);
    when(store.claimInterval(eq(7L), any())).thenReturn(false);
    when(store.intervalRemainingSeconds(7L)).thenReturn(2L);
    var jobs = service(1, 3);
    assertThatThrownBy(() -> jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(reason(e)).isEqualTo("COUNT_JOB_INTERVAL");
              assertThat(retryAfter(e)).isEqualTo(2);
            });
    verify(store).refundBudget(7L);
    verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
  }

  @Test
  void 허가가_없으면_점유_사유로_429를_낸다() throws Exception {
    var jobs = service(1, 0);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "점유",
        (w, m, t) -> {
          started.countDown();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return 1;
        });
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    var other = new StaffPrincipal(2L, 2L, 8L, "다른", StaffRole.OWNER);
    assertThatThrownBy(() -> jobs.start(other, CountJobKind.CUSTOMER, "다른 조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(reason(e)).isEqualTo("COUNT_JOB_BUSY"));
    release.countDown();
  }

  @Test
  void 작업이_간격보다_오래_걸리면_끝난_뒤_그_시간만큼_사무소_간격을_다시_건다() throws Exception {
    when(store.claimInterval(eq(7L), any())).thenReturn(true);
    var jobs = service(1, 1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "오래 걸림",
        (w, m, t) -> {
          try {
            Thread.sleep(1_300);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return 1;
        });
    var captured = org.mockito.ArgumentCaptor.forClass(Duration.class);
    org.mockito.Mockito.verify(store, org.mockito.Mockito.timeout(5_000))
        .setInterval(eq(7L), captured.capture());
    assertThat(captured.getValue()).isGreaterThanOrEqualTo(Duration.ofMillis(1_300));
  }

  @Test
  void 실행기가_작업을_거절하면_점유_사유로_429를_내고_예산과_허가와_자리를_돌려준다() {
    when(store.consumeBudget(eq(7L), any())).thenReturn(1L);
    when(store.claimInterval(eq(7L), any())).thenReturn(true);
    var jobs = service(1, 3);
    jobs.shutdown();
    assertThatThrownBy(() -> jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(reason(e)).isEqualTo("COUNT_JOB_BUSY");
              assertThat(retryAfter(e)).isEqualTo(5);
            });
    verify(store).refundBudget(7L);
    verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
  }

  @Test
  void 작업이_간격보다_짧게_끝나면_간격을_다시_걸지_않는다() throws Exception {
    when(store.claimInterval(eq(7L), any())).thenReturn(true);
    var jobs = service(1, 30);
    CountDownLatch done = new CountDownLatch(1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "짧음",
        (w, m, t) -> {
          done.countDown();
          return 1;
        });
    assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
    org.mockito.Mockito.verify(store, org.mockito.Mockito.timeout(5_000))
        .releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
    verify(store, never()).setInterval(anyLong(), any());
  }

  private void failWith(RuntimeException failure, String expectedError) throws Exception {
    var jobs = service(1, 0);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "실패 조건",
        (w, m, t) -> {
          throw failure;
        });
    org.mockito.Mockito.verify(store, org.mockito.Mockito.timeout(5_000))
        .finish(
            anyString(),
            eq(CountJobStatus.FAILED),
            anyLong(),
            any(),
            any(),
            eq(expectedError),
            any());
    awaitTrue(
        () -> {
          try {
            verify(store).releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
            return true;
          } catch (AssertionError e) {
            return false;
          }
        });
    CountDownLatch next = new CountDownLatch(1);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "실패 뒤 조건",
        (w, m, t) -> {
          next.countDown();
          return 1;
        });
    assertThat(next.await(5, TimeUnit.SECONDS)).as("실패한 작업이 서버 허가를 돌려줘야 한다").isTrue();
  }

  @Test
  void 문장_제한_시간_취소_57014는_COUNT_TIMEOUT으로_기록하고_허가와_자리를_돌려준다() throws Exception {
    failWith(
        new org.springframework.dao.QueryTimeoutException(
            "취소됨",
            new java.sql.SQLException("canceling statement due to statement timeout", "57014")),
        "COUNT_TIMEOUT");
  }

  @Test
  void 그_밖의_실패는_COUNT_FAILED로_기록하고_허가와_자리를_돌려준다() throws Exception {
    failWith(new IllegalStateException("그 밖의 실패"), "COUNT_FAILED");
  }

  @Test
  void 남은_시간이_초_미만으로_읽혀_0이면_대기_초는_1로_알리고_모르면_5로_알린다() {
    when(store.claimInterval(eq(7L), any())).thenReturn(false);
    var jobs = service(2, 3);
    when(store.intervalRemainingSeconds(7L)).thenReturn(0L);
    assertThatThrownBy(() -> jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(retryAfter(e)).isEqualTo(1));
    when(store.intervalRemainingSeconds(7L)).thenReturn(-1L);
    assertThatThrownBy(() -> jobs.start(principal, CountJobKind.CUSTOMER, "조건", (w, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(retryAfter(e)).isEqualTo(5));
  }

  @Test
  void 간격은_허가와_자리를_돌려주기_전에_연장하고_작업_제한_시간을_넘겨_걸지_않는다() throws Exception {
    when(store.claimInterval(eq(7L), any())).thenReturn(true);
    var jobs =
        new CountJobService(
            store,
            mock(JdbcClient.class),
            Clock.systemUTC(),
            new SimpleMeterRegistry(),
            1,
            2_000,
            600,
            30,
            1,
            30);
    jobs.start(
        principal,
        CountJobKind.CUSTOMER,
        "제한 시간보다 오래 걸림",
        (w, m, t) -> {
          try {
            Thread.sleep(2_600);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return 1;
        });
    var order = org.mockito.Mockito.inOrder(store);
    var captured = org.mockito.ArgumentCaptor.forClass(Duration.class);
    order.verify(store, org.mockito.Mockito.timeout(8_000)).setInterval(eq(7L), captured.capture());
    order
        .verify(store, org.mockito.Mockito.timeout(8_000))
        .releaseLane(eq(CountJobKind.CUSTOMER), eq(7L), anyString());
    assertThat(captured.getValue()).isLessThanOrEqualTo(Duration.ofMillis(2_000));
  }
}
