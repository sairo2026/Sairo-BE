package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ImportUploadDuplicateIntegrationTest extends ImportIntegrationTestBase {

  private static final String UPLOADS = "/api/import-uploads";
  private static final byte[] CONTENT = customerCsv("C-1,가람,,,");

  @Autowired private ImportLargeUploadService service;
  @Autowired private TransactionTemplate transactions;

  private long session(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/import-sessions", "{\"name\":\"합성 묶음\"}", cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("sessionId")
        .longValue();
  }

  private ResultActions start(Cookie cookie, long session, String extra) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            UPLOADS,
            "{\"fileName\":\"고객.csv\",\"size\":"
                + CONTENT.length
                + ",\"sha256\":\""
                + HmacSupport.sha256Hex(CONTENT)
                + "\",\"targetType\":\"CUSTOMER\",\"sessionId\":"
                + session
                + extra
                + "}",
            cookie));
  }

  private long started(Cookie cookie, long session, String extra) throws Exception {
    return AuthFlowSupport.json(
            start(cookie, session, extra).andExpect(status().isCreated()).andReturn())
        .get("uploadId")
        .longValue();
  }

  private void send(Cookie cookie, long uploadId) throws Exception {
    mockMvc
        .perform(
            put(UPLOADS + "/" + uploadId + "/parts/0")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(CONTENT)
                .cookie(cookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .andExpect(status().isNoContent());
  }

  private void set(long uploadId, String status, String failureCode, int createdFiles) {
    jdbcTemplate.update(
        "UPDATE import_upload SET status = ?, failure_code = ?, created_files = ?,"
            + " heartbeat_at = now() WHERE id = ?",
        status,
        failureCode,
        createdFiles,
        uploadId);
  }

  private void assertExisting(ResultActions result, long uploadId, String status) throws Exception {
    assertError(result, ErrorCode.IMPORT_UPLOAD_ALREADY_EXISTS)
        .andExpect(jsonPath("$.existingUploadId").value(uploadId))
        .andExpect(jsonPath("$.existingStatus").value(status));
  }

  @Test
  void 나누기_시작했거나_끝난_같은_파일은_확인_없이_다시_접수하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long room = session(cookie);
    long first = started(cookie, room, "");
    set(first, "SPLITTING", null, 0);

    assertExisting(start(cookie, room, ""), first, "SPLITTING");
    assertExisting(start(cookie, room, ",\"confirmDuplicate\":false"), first, "SPLITTING");
    assertExisting(start(cookie, room, ",\"sheetName\":\"다른 시트\""), first, "SPLITTING");
    set(first, "COMPLETED", null, 1);
    assertExisting(start(cookie, room, ""), first, "COMPLETED");
    assertThat(count("import_upload")).isEqualTo(1);

    started(cookie, session(cookie), "");
    long again = started(cookie, room, ",\"confirmDuplicate\":true");
    assertThat(again).isNotEqualTo(first);
    assertThat(started(cookie, room, "")).isEqualTo(again);
    assertThat(count("import_upload")).isEqualTo(3);
  }

  @Test
  void 시트를_고르지_않은_올리기와_고른_올리기를_확인_없이_함께_받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long room = session(cookie);
    long first = started(cookie, room, "");

    assertExisting(start(cookie, room, ",\"sheetName\":\"고객\""), first, "UPLOADING");
    assertThat(started(cookie, room, "")).isEqualTo(first);
    assertThat(started(cookie, room, ",\"sheetName\":\"고객\",\"confirmDuplicate\":true"))
        .isNotEqualTo(first);

    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long otherRoom = session(other);
    long named = started(other, otherRoom, ",\"sheetName\":\"고객\"");
    assertExisting(start(other, otherRoom, ""), named, "UPLOADING");
    assertThat(count("import_upload")).isEqualTo(3);
  }

  @Test
  void 다른_직원은_같은_묶음에_파일을_올리지_못한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long room = session(agent);
    started(agent, room, "");

    for (String extra : List.of("", ",\"confirmDuplicate\":true")) {
      assertError(start(cookieOf(owner), room, extra), ErrorCode.FORBIDDEN);
    }
    assertThat(count("import_upload")).isEqualTo(1);
  }

  @Test
  void 실패하거나_취소한_올리기는_두_벌이_될_수_있을_때만_다시_접수를_막는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long room = session(cookie);
    long first = started(cookie, room, "");

    for (String code : List.of("INTERNAL_ERROR", "SHEET_REQUIRED")) {
      set(first, "FAILED", code, 0);
      assertExisting(start(cookie, room, ""), first, "FAILED");
    }
    set(first, "FAILED", "PERMISSION_REVOKED", 1);
    assertExisting(start(cookie, room, ""), first, "FAILED");
    set(first, "CANCELLED", null, 1);
    assertExisting(start(cookie, room, ""), first, "CANCELLED");

    set(first, "CANCELLED", null, 0);
    long second = started(cookie, room, "");
    assertThat(second).isNotEqualTo(first);
    set(second, "FAILED", "CONTENT_MISMATCH", 0);
    assertThat(started(cookie, room, "")).isNotEqualTo(second);
  }

  @Test
  void 동시에_접수하면_올리기_하나만_만든다() throws Exception {
    TestData.Staff staff = newStaff(OfficeMembershipRole.OWNER);
    long room = session(cookieOf(staff));
    CyclicBarrier together = new CyclicBarrier(2);
    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      List<Future<ImportUploadResponse>> results =
          threads.invokeAll(
              List.of(
                  () -> {
                    together.await(10, TimeUnit.SECONDS);
                    return create(staff, room);
                  },
                  () -> {
                    together.await(10, TimeUnit.SECONDS);
                    return create(staff, room);
                  }));
      assertThat(results.get(0).get().uploadId()).isEqualTo(results.get(1).get().uploadId());
    }
    assertThat(count("import_upload")).isEqualTo(1);
  }

  @Test
  void 나누기를_시작하는_순간에_접수해도_두_벌을_만들지_않는다() throws Exception {
    TestData.Staff staff = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(staff);
    long room = session(cookie);
    long first = started(cookie, room, "");
    send(cookie, first);
    CountDownLatch splitting = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      Future<?> completing =
          threads.submit(
              () ->
                  transactions.executeWithoutResult(
                      status -> {
                        service.complete(staff.principal(), first, null);
                        splitting.countDown();
                        await(release);
                      }));
      try {
        assertThat(splitting.await(10, TimeUnit.SECONDS)).isTrue();
        Future<BusinessException> second =
            threads.submit(
                () -> catchThrowableOfType(BusinessException.class, () -> create(staff, room)));
        assertThat(
                catchThrowableOfType(TimeoutException.class, () -> second.get(1, TimeUnit.SECONDS)))
            .isNotNull();
        release.countDown();
        completing.get(30, TimeUnit.SECONDS);
        BusinessException rejected = second.get(30, TimeUnit.SECONDS);
        assertThat(rejected).isNotNull();
        assertThat(rejected.getErrorCode()).isEqualTo(ErrorCode.IMPORT_UPLOAD_ALREADY_EXISTS);
        assertThat(rejected.getDetails()).containsEntry("existingUploadId", first);
      } finally {
        release.countDown();
      }
    }
    assertThat(count("import_upload")).isEqualTo(1);
  }

  @Test
  void 나누는_중에는_지우지_않고_실패로_끝나면_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = started(cookie, session(cookie), "");
    set(id, "SPLITTING", null, 0);

    assertError(
        mockMvc.perform(deleteAs(UPLOADS + "/" + id, cookie)), ErrorCode.INVALID_TRANSITION);
    assertThat(statusOf(id)).isEqualTo("SPLITTING");

    set(id, "FAILED", "INTERNAL_ERROR", 0);
    mockMvc.perform(deleteAs(UPLOADS + "/" + id, cookie)).andExpect(status().isNoContent());
    assertThat(statusOf(id)).isEqualTo("CANCELLED");
  }

  private String statusOf(long id) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM import_upload WHERE id = ?", String.class, id);
  }

  private ImportUploadResponse create(TestData.Staff staff, long room) {
    return service.create(
        staff.principal(),
        new ImportUploadCreateRequest(
            "고객.csv",
            (long) CONTENT.length,
            HmacSupport.sha256Hex(CONTENT),
            "CUSTOMER",
            room,
            null,
            null),
        null);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timeout");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
