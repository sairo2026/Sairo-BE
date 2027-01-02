package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.dto.request.ImportUploadCreateRequest;
import com.sairo.be.domain.migration.dto.response.ImportUploadResponse;
import com.sairo.be.domain.migration.service.ImportLargeUploadService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.import.large-upload-max-bytes=31457280",
      "sairo.import.xls-chunks-enabled=true",
      "sairo.part-upload-receive-slots=1",
      "sairo.import.part-upload-wait-seconds=2"
    })
class ImportLargeUploadLimitIntegrationTest extends ImportIntegrationTestBase {

  private static final byte[] CONTENT = customerCsv("C-1,홍길동,010-1234-5678,,");

  @Autowired private ImportLargeUploadService service;

  private ResultActions declare(Cookie cookie, String fileName, long size) throws Exception {
    String body = "{\"fileName\":\"%s\",\"size\":%d,\"sha256\":\"%s\",\"targetType\":\"CUSTOMER\"}";
    return mockMvc.perform(
        jsonPostAs("/api/import-uploads", body.formatted(fileName, size, "0".repeat(64)), cookie));
  }

  @Test
  void 이력이_알린_한도까지만_받고_한_바이트라도_넘으면_거절한다() throws Exception {
    Cookie reader = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    JsonNode told =
        AuthFlowSupport.json(
                mockMvc
                    .perform(authedGet("/api/import-batches", reader))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("largeUpload");
    assertThat(told.get("maxBytes").asLong()).isEqualTo(31_457_280);
    assertThat(told.get("xlsMaxBytes").asLong()).isEqualTo(20L * 1024 * 1024);

    for (Map.Entry<String, String> each :
        Map.of("고객.csv", "maxBytes", "고객.xlsx", "maxBytes", "고객.xls", "xlsMaxBytes").entrySet()) {
      Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
      long limit = told.get(each.getValue()).asLong();
      assertError(declare(cookie, each.getKey(), limit + 1), ErrorCode.FILE_TOO_LARGE);
      declare(cookie, each.getKey(), limit).andExpect(status().isCreated());
    }
  }

  private ImportUploadResponse started(TestData.Staff staff) {
    return service.create(
        staff.principal(),
        new ImportUploadCreateRequest(
            "고객.csv",
            (long) CONTENT.length,
            HmacSupport.sha256Hex(CONTENT),
            "CUSTOMER",
            null,
            null,
            null),
        null);
  }

  private static InputStream pausing(Runnable pause) {
    AtomicBoolean paused = new AtomicBoolean();
    return new ByteArrayInputStream(CONTENT) {
      @Override
      public synchronized int read(byte[] buffer, int offset, int length) {
        if (paused.compareAndSet(false, true)) {
          pause.run();
        }
        return super.read(buffer, offset, length);
      }
    };
  }

  @Test
  void 여러_사무소가_동시에_보낸_조각은_자리가_날_때까지_본문을_읽지_않고_기다린다() throws Exception {
    TestData.Staff first = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff second = newStaff(OfficeMembershipRole.OWNER);
    long firstUpload = started(first).uploadId();
    long secondUpload = started(second).uploadId();
    InputStream waiting = new ByteArrayInputStream(CONTENT);
    AtomicInteger unread = new AtomicInteger();
    try (ExecutorService sender = Executors.newSingleThreadExecutor()) {
      AtomicReference<Future<?>> sent = new AtomicReference<>();
      InputStream slow =
          pausing(
              () -> {
                sent.set(
                    sender.submit(
                        () ->
                            service.part(
                                second.principal(), secondUpload, 0, waiting, CONTENT.length)));
                try {
                  Thread.sleep(700);
                  unread.set(waiting.available());
                } catch (InterruptedException | IOException e) {
                  throw new IllegalStateException(e);
                }
              });

      service.part(first.principal(), firstUpload, 0, slow, CONTENT.length);
      sent.get().get(10, TimeUnit.SECONDS);
    }

    assertThat(unread.get()).isEqualTo(CONTENT.length);
    assertThat(service.get(first.principal(), firstUpload).receivedParts()).containsExactly(0);
    assertThat(service.get(second.principal(), secondUpload).receivedParts()).containsExactly(0);
  }

  @Test
  void 기다려도_자리가_나지_않으면_본문을_읽지_않고_잠시_뒤에_다시_보내게_한다() {
    TestData.Staff first = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff second = newStaff(OfficeMembershipRole.OWNER);
    long firstUpload = started(first).uploadId();
    long secondUpload = started(second).uploadId();
    ByteArrayInputStream waiting = new ByteArrayInputStream(CONTENT);
    AtomicReference<BusinessException> rejected = new AtomicReference<>();
    InputStream slow =
        pausing(
            () -> {
              try {
                service.part(second.principal(), secondUpload, 0, waiting, CONTENT.length);
              } catch (BusinessException e) {
                rejected.set(e);
              }
            });

    service.part(first.principal(), firstUpload, 0, slow, CONTENT.length);

    assertThat(rejected.get()).isNotNull();
    assertThat(rejected.get().getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
    assertThat(rejected.get().getDetails()).containsEntry("retryAfterSeconds", 2L);
    assertThat(waiting.available()).isEqualTo(CONTENT.length);
    service.part(second.principal(), secondUpload, 0, waiting, CONTENT.length);
    assertThat(service.get(second.principal(), secondUpload).receivedParts()).containsExactly(0);
  }
}
