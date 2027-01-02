package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.AttachmentScanner;
import com.sairo.be.global.port.AttachmentScanner.Verdict;
import com.sairo.be.global.port.prod.ScannerFixtures;
import com.sairo.be.global.support.UploadedFileScan.UploadedFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class UploadedFileScanTest {

  private static final Duration SHORT = Duration.ofMillis(300);

  private static List<UploadedFile> files(int count) {
    return Collections.nCopies(count, new UploadedFile("file", "application/pdf", new byte[] {1}));
  }

  private static void assertUnavailable(UploadedFileScan scan, List<UploadedFile> files) {
    BusinessException failure =
        catchThrowableOfType(BusinessException.class, () -> scan.requireClean(files));
    assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
    assertThat(failure.getDetails()).containsEntry("retryAfterSeconds", 30);
  }

  @Test
  void 꺼져_있으면_검사기를_부르지_않는다() {
    AtomicInteger calls = new AtomicInteger();
    UploadedFileScan scan =
        new UploadedFileScan(
            (name, type, content) -> {
              calls.incrementAndGet();
              return Verdict.REJECTED;
            },
            false);

    assertThatCode(() -> scan.requireClean(files(1))).doesNotThrowAnyException();
    assertThat(calls).hasValue(0);
  }

  @Test
  void 검사기가_실패하면_저장하지_않고_다시_시도하게_하며_자리를_돌려준다() {
    AtomicInteger calls = new AtomicInteger();
    UploadedFileScan scan =
        new UploadedFileScan(
            (name, type, content) -> {
              if (calls.incrementAndGet() <= UploadedFileScan.SLOTS * 2) {
                throw new IllegalStateException("down");
              }
              return Verdict.CLEAN;
            },
            true,
            Duration.ofSeconds(5));

    for (int i = 0; i < UploadedFileScan.SLOTS * 2; i++) {
      assertUnavailable(scan, files(1));
    }
    assertThatCode(() -> scan.requireClean(files(3))).doesNotThrowAnyException();
  }

  @Test
  void 파일이_여럿이어도_전체_시간을_넘기지_않고_멈춘_검사를_끊는다() throws Exception {
    CountDownLatch interrupted = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    AttachmentScanner slow =
        (name, type, content) -> {
          if (calls.incrementAndGet() == 1) {
            return Verdict.CLEAN;
          }
          try {
            Thread.sleep(Duration.ofMinutes(1));
          } catch (InterruptedException e) {
            interrupted.countDown();
          }
          return Verdict.CLEAN;
        };

    assertUnavailable(new UploadedFileScan(slow, true, SHORT), files(3));

    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(calls).hasValue(2);
  }

  @Test
  void 보낸_파일을_읽지_않는_검사기도_정한_시간에_끊고_자리를_돌려준다() throws Exception {
    byte[] large = new byte[20 * 1024 * 1024];
    try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      AttachmentScanner silent = ScannerFixtures.clamAv(server.getLocalPort());
      AtomicInteger calls = new AtomicInteger();
      UploadedFileScan scan =
          new UploadedFileScan(
              (name, type, content) ->
                  calls.incrementAndGet() <= UploadedFileScan.SLOTS
                      ? silent.scan(name, type, content)
                      : Verdict.CLEAN,
              true,
              Duration.ofSeconds(2));
      for (int i = 0; i < UploadedFileScan.SLOTS; i++) {
        assertUnavailable(scan, List.of(new UploadedFile("file", "application/pdf", large)));
      }
      assertThatCode(() -> scan.requireClean(files(UploadedFileScan.SLOTS)))
          .doesNotThrowAnyException();
    }
  }
}
