package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.migration.dto.request.GoogleSheetImportRequest;
import com.sairo.be.domain.migration.dto.response.GoogleSheetImportResponse;
import com.sairo.be.domain.migration.dto.response.ImportBatchStatusResponse;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.FakeGoogle;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class GoogleSheetImportServiceTest {

  private final FakeGoogle google = new FakeGoogle();
  private final CountDownLatch release = new CountDownLatch(1);
  private final ImportUploadService uploads = mock(ImportUploadService.class);
  private final ImportBatchStatusResponse created = mock(ImportBatchStatusResponse.class);
  private final Map<String, String> lanes = new ConcurrentHashMap<>();
  private final Map<String, Long> expirations = new ConcurrentHashMap<>();
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final ValueOperations<String, String> values = mock();
  private final AtomicInteger renewals = new AtomicInteger();
  private volatile boolean redisDown;
  private volatile boolean failRelease;
  private final AtomicInteger releaseFailures = new AtomicInteger();
  private final GoogleSheetLane lane =
      new GoogleSheetLane(redis, Duration.ofSeconds(1), Duration.ofMillis(100));

  @BeforeEach
  void prepare() {
    google.export(new byte[] {1});
    when(uploads.beforeGoogleSheet(any(), anyString(), any(), any(), any()))
        .thenReturn(Optional.empty());
    when(uploads.receiveGoogleSheet(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(created);
    when(redis.opsForValue()).thenReturn(values);
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
        .thenAnswer(
            call -> {
              String key = call.getArgument(0);
              expire(key);
              boolean acquired = lanes.putIfAbsent(key, call.<String>getArgument(1)) == null;
              if (acquired) {
                expirations.put(key, System.nanoTime() + call.<Duration>getArgument(2).toNanos());
              }
              return acquired;
            });
    when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
        .thenAnswer(
            call -> {
              String key = call.<List<String>>getArgument(1).get(0);
              String owner = call.getArgument(2);
              if (redisDown) {
                throw new RedisConnectionFailureException("down");
              }
              expire(key);
              if (call.getArguments().length == 3) {
                if (failRelease) {
                  releaseFailures.incrementAndGet();
                  throw new RedisConnectionFailureException("release unavailable");
                }
                return lanes.remove(key, owner) ? 1L : 0L;
              }
              if (!owner.equals(lanes.get(key))) {
                return 0L;
              }
              renewals.incrementAndGet();
              long millis = Long.parseLong(call.getArgument(3));
              expirations.put(key, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis));
              return 1L;
            });
  }

  private void expire(String key) {
    Long until = expirations.get(key);
    if (until != null && System.nanoTime() - until >= 0) {
      lanes.remove(key);
      expirations.remove(key);
    }
  }

  @Test
  void 내려받는_동안_실행권을_잃으면_저장_진입과_후속_권한_철회를_모두_차단한다() {
    google.beforeExport(() -> lanes.replaceAll((key, owner) -> "later-owner"));
    assertRefused(service(40_000), 1, ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    verify(uploads, times(1)).beforeGoogleSheet(any(), any(), any(), any(), any());
    org.mockito.Mockito.verifyNoMoreInteractions(uploads);
    assertThat(google.revoked()).isZero();
    assertThat(lanes).containsValue("later-owner");
  }

  @Test
  void 저장_실패_전에_소유자가_바뀌면_후속_토큰을_철회하지_않는다() {
    save(
        () -> {
          lanes.replaceAll((key, owner) -> "later-owner");
          throw new BusinessException(ErrorCode.FORBIDDEN);
        });
    assertRefused(service(40_000), 1, ErrorCode.FORBIDDEN);
    assertThat(google.revoked()).isZero();
  }

  @AfterEach
  void close() {
    release.countDown();
    lane.destroy();
    google.close();
  }

  private GoogleSheetImportService service(long deadlineMillis) {
    return new GoogleSheetImportService(
        new GoogleSheetsPolicy(true, "client", "picker", "1234", "", ""),
        GoogleDriveClients.at(google.url()),
        uploads,
        lane,
        deadlineMillis);
  }

  private static GoogleSheetImportResponse receive(GoogleSheetImportService service, long staff) {
    return service.receive(
        new StaffPrincipal(staff, staff, 1L, "시험", StaffRole.OWNER),
        new GoogleSheetImportRequest(
            "synthetic-file-0001",
            "synthetic.token-for_test-" + UUID.randomUUID(),
            "CUSTOMER",
            null),
        null);
  }

  private static void assertRefused(GoogleSheetImportService service, long staff, ErrorCode code) {
    assertThatThrownBy(() -> receive(service, staff))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(code));
  }

  @Test
  void 실행권을_얻기_전에는_이미_만든_건이_있는지도_보지_않는다() throws Exception {
    GoogleSheetImportService service = service(40_000);
    CountDownLatch reading = new CountDownLatch(1);
    google.beforeExport(
        () -> {
          reading.countDown();
          release.await(20, TimeUnit.SECONDS);
        });
    CompletableFuture<GoogleSheetImportResponse> first =
        CompletableFuture.supplyAsync(() -> receive(service, 1));
    assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();

    assertRefused(service, 1, ErrorCode.RATE_LIMITED);

    verify(uploads, times(1)).beforeGoogleSheet(any(), any(), any(), any(), any());
    release.countDown();
    assertThat(first.get(20, TimeUnit.SECONDS).batch()).isSameAs(created);
  }

  @Test
  void 서버에서_네_건이_도는_동안_다섯째는_기다리게_하고_끝나면_받는다() throws Exception {
    GoogleSheetImportService service = service(40_000);
    CountDownLatch reading = new CountDownLatch(4);
    google.beforeExport(
        () -> {
          reading.countDown();
          release.await(20, TimeUnit.SECONDS);
        });
    List<CompletableFuture<GoogleSheetImportResponse>> running = new ArrayList<>();
    for (long staff = 1; staff <= 4; staff++) {
      long id = staff;
      CompletableFuture<GoogleSheetImportResponse> started = new CompletableFuture<>();
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  started.complete(receive(service, id));
                } catch (RuntimeException e) {
                  started.completeExceptionally(e);
                }
              });
      running.add(started);
    }
    assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();
    long calls = google.calls().size();

    assertRefused(service, 5, ErrorCode.RATE_LIMITED);

    assertThat(google.calls()).hasSize((int) calls);
    release.countDown();
    for (CompletableFuture<GoogleSheetImportResponse> each : running) {
      assertThat(each.get(20, TimeUnit.SECONDS).accessRevoked()).isTrue();
    }
    assertThat(receive(service, 5).batch()).isSameAs(created);
  }

  @Test
  void 내려받기는_저장과_철회_시간을_남기고_끝낸다() {
    google.beforeExport(() -> release.await(20, TimeUnit.SECONDS));
    long started = System.nanoTime();

    assertRefused(service(17_000), 1, ErrorCode.GOOGLE_SHEET_UNAVAILABLE);

    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(12));
    assertThat(google.revoked()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 저장이_전체_시간을_넘겨_끝나도_철회를_한_번_보낸다(boolean saved) {
    when(uploads.receiveGoogleSheet(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              Thread.sleep(17_500);
              if (!saved) {
                throw new BusinessException(ErrorCode.FORBIDDEN);
              }
              return created;
            });

    if (saved) {
      assertThat(receive(service(17_000), 1).accessRevoked()).isTrue();
    } else {
      assertRefused(service(17_000), 1, ErrorCode.FORBIDDEN);
    }

    assertThat(google.revoked()).isEqualTo(1);
  }

  @Test
  void 구글_연결이_끊겨도_실행권이_있으면_철회를_한_번_시도하고_읽기_오류를_돌려준다() {
    google.beforeExport(
        () -> {
          throw new IOException("dropped");
        });
    google.revoke(FakeGoogle.Answer.json(503, ""));

    assertRefused(service(40_000), 1, ErrorCode.GOOGLE_SHEET_UNAVAILABLE);

    assertThat(google.revoked()).isEqualTo(1);
    assertThat(lanes).isEmpty();
  }

  private void save(Runnable whileSaving) {
    doAnswer(
            call -> {
              whileSaving.run();
              call.<Runnable>getArgument(7).run();
              return created;
            })
        .when(uploads)
        .receiveGoogleSheet(any(), any(), any(), any(), any(), any(), any(), any());
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void 저장이_실행권_기한보다_길어도_같은_직원의_다른_요청은_들어오지_못하고_끝나면_늘리기를_멈춘다() {
    GoogleSheetImportService service = service(40_000);
    save(
        () -> {
          pause(2_500);
          assertRefused(service, 1, ErrorCode.RATE_LIMITED);
        });

    assertThat(receive(service, 1).accessRevoked()).isTrue();

    assertThat(google.read()).isEqualTo(2);
    assertThat(google.revoked()).isEqualTo(1);
    assertThat(lanes).isEmpty();
    int renewed = renewals.get();
    assertThat(renewed).isGreaterThan(1);
    pause(500);
    assertThat(renewals).hasValue(renewed);
    save(
        () -> {
          throw new BusinessException(ErrorCode.FORBIDDEN);
        });
    assertRefused(service, 1, ErrorCode.FORBIDDEN);
    renewed = renewals.get();
    pause(500);
    assertThat(renewals).hasValue(renewed);
  }

  @Test
  void 저장하는_동안_실행권을_잃었으면_커밋하기_전에_멈추고_다른_요청의_토큰을_철회하지_않는다() {
    GoogleSheetImportService service = service(40_000);
    save(() -> lanes.replaceAll((key, owner) -> "later-owner"));

    assertRefused(service, 1, ErrorCode.GOOGLE_SHEET_UNAVAILABLE);

    assertThat(google.revoked()).isZero();
    assertThat(lanes).containsValue("later-owner");
  }

  @Test
  void 실행권을_확인하지_못하면_저장하지도_철회하지도_않는다() {
    GoogleSheetImportService service = service(40_000);
    save(() -> redisDown = true);

    assertRefused(service, 1, ErrorCode.GOOGLE_SHEET_UNAVAILABLE);

    assertThat(google.revoked()).isZero();
  }

  @Test
  void 여러_요청이_돌아도_늘리는_스레드는_하나다() {
    long before = renewalThreads();
    List<GoogleSheetLane.Hold> holds = new ArrayList<>();
    for (long staff = 1; staff <= 20; staff++) {
      holds.add(lane.acquire(staff));
    }
    pause(1_500);

    assertThat(lanes).hasSize(20);
    holds.forEach(GoogleSheetLane.Hold::requireHeld);
    assertThat(renewalThreads() - before).isEqualTo(1);
    holds.forEach(GoogleSheetLane.Hold::close);
    assertThat(lanes).isEmpty();
  }

  private static long renewalThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getName().equals("google-sheet-lane"))
        .count();
  }

  @Test
  void Redis가_안_되면_구글을_읽지_않고_파일로_올리게_한다() {
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
        .thenThrow(new RedisConnectionFailureException("down"));

    assertRefused(service(40_000), 1, ErrorCode.GOOGLE_SHEET_UNAVAILABLE);

    assertThat(ErrorCode.GOOGLE_SHEET_UNAVAILABLE.getMessage()).contains("파일로 올려");
    assertThat(google.calls()).isEmpty();
    verify(uploads, never()).beforeGoogleSheet(any(), any(), any(), any(), any());
  }

  @Test
  void 실행권_반납이_실패해도_이미_만든_건을_돌려준다() {
    failRelease = true;
    assertThat(receive(service(40_000), 1).batch()).isSameAs(created);
    assertThat(renewals.get()).isPositive();
    assertThat(releaseFailures.get()).isOne();
  }

  @Test
  void 저장_시간보다_짧은_제한_시간으로는_시작하지_않는다() {
    assertThatThrownBy(() -> service(15_000)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void 철회가_실패해도_이미_만든_건을_돌려준다() {
    google.revoke(FakeGoogle.Answer.json(500, ""));

    GoogleSheetImportResponse response = receive(service(40_000), 1);

    assertThat(response.batch()).isSameAs(created);
    assertThat(response.accessRevoked()).isFalse();
  }
}
