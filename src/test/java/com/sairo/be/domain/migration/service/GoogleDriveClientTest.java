package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.FakeGoogle;
import com.sairo.be.support.FakeGoogle.Answer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class GoogleDriveClientTest {

  private static final String FILE = "synthetic-file-0001";
  private static final String TOKEN = "synthetic.token-for_test/0001+==";

  private final FakeGoogle google = new FakeGoogle();

  @AfterEach
  void close() {
    google.close();
  }

  private GoogleDriveClient client(long deadlineMillis) {
    return new GoogleDriveClient(google.url(), google.url(), deadlineMillis);
  }

  private void assertCode(ErrorCode expected) {
    assertThatThrownBy(() -> client(5_000).read(FILE, TOKEN))
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(expected));
  }

  @Test
  void 고른_시트만_읽고_토큰은_인증_머리말로만_보낸다() {
    google.export("xlsx".getBytes(StandardCharsets.UTF_8));

    GoogleDriveClient.Sheet sheet = client(5_000).read(FILE, TOKEN);

    assertThat(sheet.name()).isEqualTo("고객 명단");
    assertThat(sheet.content()).isEqualTo("xlsx".getBytes(StandardCharsets.UTF_8));
    assertThat(sheet.toString()).doesNotContain("고객");
    assertThat(google.calls())
        .extracting(FakeGoogle.Call::path)
        .containsExactly("/drive/v3/files/" + FILE, "/drive/v3/files/" + FILE + "/export");
    assertThat(google.calls())
        .allSatisfy(
            call -> {
              assertThat(call.method()).isEqualTo("GET");
              assertThat(call.authorization()).isEqualTo("Bearer " + TOKEN);
              assertThat(call.query()).doesNotContain("token");
            });
  }

  @ParameterizedTest
  @CsvSource({
    "401,authError,GOOGLE_SHEET_AUTH_EXPIRED",
    "403,appNotAuthorizedToFile,GOOGLE_SHEET_ACCESS_DENIED",
    "403,insufficientFilePermissions,GOOGLE_SHEET_ACCESS_DENIED",
    "403,somethingNew,GOOGLE_SHEET_ACCESS_DENIED",
    "403,exportSizeLimitExceeded,GOOGLE_SHEET_TOO_LARGE",
    "403,fileNotExportable,GOOGLE_SHEET_NOT_SUPPORTED",
    "403,rateLimitExceeded,GOOGLE_SHEET_UNAVAILABLE",
    "403,userRateLimitExceeded,GOOGLE_SHEET_UNAVAILABLE",
    "403,accessNotConfigured,GOOGLE_SHEET_UNAVAILABLE",
    "404,notFound,GOOGLE_SHEET_ACCESS_DENIED",
    "429,rateLimitExceeded,GOOGLE_SHEET_UNAVAILABLE",
    "500,backendError,GOOGLE_SHEET_UNAVAILABLE",
    "503,backendError,GOOGLE_SHEET_UNAVAILABLE"
  })
  void 구글_오류를_파일로_이어_갈_수_있는_오류로_바꾸고_내용은_로그에_남기지_않는다(
      int status, String reason, ErrorCode expected, CapturedOutput output) {
    google.metadata(Answer.error(status, reason));
    assertCode(expected);
    google.metadata("고객 명단", FakeGoogle.SHEET, false);
    google.export(Answer.error(status, reason));
    assertCode(expected);

    assertThat(output.getAll()).doesNotContain(TOKEN, FILE, "고객 명단", "private detail");
  }

  @Test
  void 구글_시트가_아니거나_휴지통에_있으면_내려받지_않는다() {
    google.metadata("계약서", "application/pdf", false);
    assertCode(ErrorCode.GOOGLE_SHEET_NOT_SUPPORTED);
    google.metadata("고객 명단", FakeGoogle.SHEET, true);
    assertCode(ErrorCode.GOOGLE_SHEET_ACCESS_DENIED);

    assertThat(google.calls()).noneMatch(call -> call.path().endsWith("/export"));
  }

  @Test
  void 다른_주소로_넘기는_응답은_따라가지_않는다() {
    google.metadata(new Answer(302, new byte[0], google.url() + "/elsewhere"));

    assertCode(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    assertThat(google.calls()).noneMatch(call -> call.path().equals("/elsewhere"));
  }

  @Test
  void 읽을_수_없는_응답과_빈_내용은_잠시_뒤_다시_하게_한다() {
    google.metadata(Answer.json(200, "<html>"));
    assertCode(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    google.metadata(new Answer(200, new byte[70 * 1024], null));
    assertCode(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    google.metadata("고객 명단", FakeGoogle.SHEET, false);
    google.export(new byte[0]);
    assertCode(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
  }

  @Test
  void 파일_한도를_넘는_내용은_끝까지_받지_않고_거절한다() {
    google.export(new byte[(int) SpreadsheetParser.MAX_BYTES + 1]);

    assertCode(ErrorCode.GOOGLE_SHEET_TOO_LARGE);
  }

  @Test
  void 정한_시간을_넘기면_기다리지_않고_끝낸다() {
    CountDownLatch release = new CountDownLatch(1);
    google.beforeExport(release::await);
    long started = System.nanoTime();

    assertThatThrownBy(() -> client(500).read(FILE, TOKEN))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GOOGLE_SHEET_UNAVAILABLE));

    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    release.countDown();
  }

  @Test
  void 철회는_본문으로_보내고_이미_풀린_토큰은_풀린_것으로_본다() {
    assertThat(client(5_000).revoke(TOKEN)).isTrue();
    google.revoke(Answer.json(400, "{\"error\":\"invalid_token\"}"));
    assertThat(client(5_000).revoke(TOKEN)).isTrue();
    google.revoke(Answer.json(400, "{\"error\":\"invalid_request\"}"));
    assertThat(client(5_000).revoke(TOKEN)).isFalse();
    google.revoke(Answer.json(503, ""));
    assertThat(client(5_000).revoke(TOKEN)).isFalse();

    assertThat(google.calls())
        .allSatisfy(
            call -> {
              assertThat(call.method()).isEqualTo("POST");
              assertThat(call.query()).isNull();
              assertThat(call.body()).startsWith("token=synthetic.token-for_test%2F0001%2B");
            });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://www.googleapis.com",
        "https://www.googleapis.com.example.com",
        "https://example.com",
        "https://www.googleapis.com@example.com",
        "http://169.254.169.254"
      })
  void 구글이_아닌_주소로는_시작하지_않는다(String url) {
    assertThatThrownBy(() -> new GoogleDriveClient(url, "https://oauth2.googleapis.com", 1_000))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new GoogleDriveClient("https://www.googleapis.com", url, 1_000))
        .isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "고객 명단|고객 명단.xlsx",
        "2026/12 고객|2026 12 고객.xlsx",
        "../../비밀|.. .. 비밀.xlsx",
        "''|구글 시트.xlsx"
      })
  void 시트_이름으로_안전한_파일_이름을_만든다(String name, String expected) {
    assertThat(GoogleSheetImportService.fileName(name)).isEqualTo(expected);
  }
}
