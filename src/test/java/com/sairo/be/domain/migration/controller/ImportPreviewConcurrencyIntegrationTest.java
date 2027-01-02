package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportRowCorrectionJdbcRepository;
import com.sairo.be.domain.migration.service.ImportFileReader;
import com.sairo.be.domain.migration.service.ImportPermissions;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class ImportPreviewConcurrencyIntegrationTest extends ImportIntegrationTestBase {

  @MockitoSpyBean private ImportFileReader fileReader;
  @Autowired private ImportPermissions permissions;
  @Autowired private ImportRowCorrectionJdbcRepository corrections;

  private void revokeDuringLoad(TestData.Staff owner, TestData.Staff agent) {
    afterNextLoad(() -> permissions.set(owner.principal(), agent.membership().getId(), false));
  }

  private void afterNextLoad(Runnable change) {
    var first = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              Object loaded = invocation.callRealMethod();
              if (first.getAndSet(false)) {
                CompletableFuture.runAsync(change).get(10, TimeUnit.SECONDS);
              }
              return loaded;
            })
        .when(fileReader)
        .load(any(), any());
  }

  @Test
  void 읽는_중_회수하면_미리보기_상태와_응답을_확정하지_않고_대표는_계속_조회한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long batch = readyCustomerBatch(member, "S-1,합성자료,,,");
    revokeDuringLoad(owner, agent);

    assertThat(preview(batch, member).getStatus()).isEqualTo(403);
    assertThat(batchStatus(batch)).isEqualTo("MAPPING");
    assertThat(preview(batch, cookieOf(owner)).getStatus()).isEqualTo(200);
    assertThat(preview(batch, member).getStatus()).isEqualTo(403);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/rows", "/failed-rows.csv", "/failed-rows.csv?retry=true"})
  void 결과_파일을_읽는_중_회수하면_행과_재시도용_파일을_반환하지_않는다(String path) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long batch = readyCustomerBatch(member, "S-1,합성성공,,,", "F-2,,,,");
    executeBatch(member, batch);
    revokeDuringLoad(owner, agent);

    String url = "/api/import-batches/" + batch + path;
    assertError(mockMvc.perform(authedGet(url, member)), ErrorCode.FORBIDDEN);
    mockMvc.perform(authedGet(url, cookieOf(owner))).andExpect(status().isOk());
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 실패행_CSV_생성_중_수정된_배치는_다시_요청해야_최신_교정값을_받는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyCustomerBatch(cookie, "F-1,교정전,,오류,");
    executeBatch(cookie, batch);
    afterNextLoad(() -> corrections.save(batch, 2, Map.of("customerName", "교정후")));
    String url = "/api/import-batches/" + batch + "/failed-rows.csv?retry=true";

    assertError(mockMvc.perform(authedGet(url, cookie)), ErrorCode.VERSION_CONFLICT);
    String csv =
        mockMvc
            .perform(authedGet(url, cookie))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    assertThat(csv).contains("F-1,교정후,,오류,").doesNotContain("교정전");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"/rows?outcome=FAILED", "/failed-rows.csv", "/failed-rows.csv?retry=true"})
  void 읽는_도중_원본이_만료되면_실패행과_CSV를_반환하지_않는다(String path) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyCustomerBatch(cookie, "F-1,합성실패,,오류,");
    executeBatch(cookie, batch);
    afterNextLoad(
        () ->
            jdbcTemplate.update(
                "UPDATE import_batch SET file_deleted_at = now() WHERE id = ?", batch));
    String url = "/api/import-batches/" + batch + path;

    var expired =
        assertError(mockMvc.perform(authedGet(url, cookie)), ErrorCode.IMPORT_FILE_DELETED)
            .andReturn()
            .getResponse();
    assertThat(expired.getContentAsString(StandardCharsets.UTF_8)).doesNotContain("합성실패");
    assertError(mockMvc.perform(authedGet(url, cookie)), ErrorCode.IMPORT_FILE_DELETED);
  }

  @Test
  void 실행_준비_중_회수하면_이전_형식의_자동_열_보정도_저장하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long batch = readyCustomerBatch(member, "S-1,합성자료,,,추가");
    assertThat(
            jdbcTemplate.update(
                "DELETE FROM import_mapping_item WHERE source_column = '메모'"
                    + " AND mapping_version_id IN (SELECT id FROM import_mapping_version"
                    + " WHERE import_batch_id = ?)",
                batch))
        .isOne();
    long before = count("import_mapping_item");
    revokeDuringLoad(owner, agent);

    executeBatch(member, batch);

    assertThat(batchStatus(batch)).isEqualTo("FAILED");
    assertThat(count("import_mapping_item")).isEqualTo(before);
    assertThat(count("customer")).isZero();
  }

  @Test
  void 같은_배치에_동시에_온_미리보기는_파일을_한_번만_읽고_같은_응답을_준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "1,홍길동,01012345678,,", "2,김철수,,,");
    slowLoads(new AtomicInteger(), new AtomicInteger());

    List<MockHttpServletResponse> responses = concurrently(4, () -> preview(batchId, cookie));

    verify(fileReader, times(1)).load(any(), any());
    for (MockHttpServletResponse response : responses) {
      assertThat(response.getStatus()).isEqualTo(200);
      assertThat(response.getContentAsString()).isEqualTo(responses.get(0).getContentAsString());
    }
  }

  @Test
  void 완료된_미리보기_네_건을_재사용하고_다섯째가_완료되면_가장_오래된_결과만_비운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    var batchIds = new ArrayList<Long>();
    for (int i = 0; i < 5; i++) {
      batchIds.add(readyCustomerBatch(cookie, "1,고객" + i + ",01012345678,,"));
    }
    for (long batchId : batchIds.subList(0, 4)) {
      assertThat(preview(batchId, cookie).getStatus()).isEqualTo(200);
    }
    for (long batchId : batchIds.subList(0, 4)) {
      assertThat(preview(batchId, cookie).getStatus()).isEqualTo(200);
    }
    verify(fileReader, times(4)).load(any(), any());

    assertThat(preview(batchIds.get(4), cookie).getStatus()).isEqualTo(200);
    for (long batchId : batchIds.subList(1, 5)) {
      assertThat(preview(batchId, cookie).getStatus()).isEqualTo(200);
    }
    verify(fileReader, times(5)).load(any(), any());
    assertThat(preview(batchIds.get(0), cookie).getStatus()).isEqualTo(200);
    verify(fileReader, times(6)).load(any(), any());
  }

  @Test
  void 계산_중_열_대응을_바꾸면_이전_미리보기는_새_매핑의_상태를_바꾸지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "1,기존이름,01012345678,,새이름");
    long firstVersion = batchVersion(batchId);
    var loading = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var first = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              if (first.getAndSet(false)) {
                loading.countDown();
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
              }
              return invocation.callRealMethod();
            })
        .when(fileReader)
        .load(any(), any());

    try (var worker = Executors.newSingleThreadExecutor()) {
      Future<MockHttpServletResponse> outdated = worker.submit(() -> preview(batchId, cookie));
      try {
        assertThat(loading.await(15, TimeUnit.SECONDS)).isTrue();
        String remapped =
            CUSTOMER_MAPPING
                .replace(
                    "성명\",\"targetField\":\"customerName", "성명\",\"targetField\":\"customerMemo")
                .replace(
                    "메모\",\"targetField\":\"customerMemo", "메모\",\"targetField\":\"customerName");
        assertThat(confirmMapping(cookie, batchId, remapped).path("version").asLong())
            .isEqualTo(firstVersion + 1);
      } finally {
        release.countDown();
      }
      assertThat(outdated.get(15, TimeUnit.SECONDS).getStatus()).isEqualTo(409);
    }
    assertThat(batchStatus(batchId)).isEqualTo("MAPPING");
    mockMvc
        .perform(authedGet("/api/import-batches/" + batchId + "/preview", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rows[0].normalizedValues.customerName").value("새이름"));
    assertThat(batchStatus(batchId)).isEqualTo("PREVIEW");
  }

  @Test
  void 서로_다른_배치의_미리보기는_최대_두_건을_계산하고_사무소가_섞이지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie ownerCookie = cookieOf(owner);
    Cookie otherCookie = cookieOf(other);
    long first = readyCustomerBatch(ownerCookie, "1,홍길동,01012345678,,");
    long second = readyCustomerBatch(otherCookie, "1,김철수,01022223333,,");
    long third = readyCustomerBatch(otherCookie, "1,박민수,01033334444,,");
    AtomicInteger running = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    slowLoads(running, peak);

    List<MockHttpServletResponse> responses = new ArrayList<>();
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      Future<MockHttpServletResponse> a = pool.submit(() -> preview(first, ownerCookie));
      Future<MockHttpServletResponse> b = pool.submit(() -> preview(second, otherCookie));
      Future<MockHttpServletResponse> c = pool.submit(() -> preview(third, otherCookie));
      responses.add(a.get());
      responses.add(b.get());
      responses.add(c.get());
    } finally {
      pool.shutdownNow();
    }

    verify(fileReader, times(3)).load(any(), any());
    assertThat(peak.get()).isEqualTo(2);
    assertThat(responses).allSatisfy(response -> assertThat(response.getStatus()).isEqualTo(200));
    assertThat(responses.get(0).getContentAsString()).contains("홍길동").doesNotContain("김철수");
    assertThat(responses.get(1).getContentAsString()).contains("김철수").doesNotContain("홍길동");
    assertThat(responses.get(2).getContentAsString()).contains("박민수").doesNotContain("홍길동", "김철수");
  }

  private void slowLoads(AtomicInteger running, AtomicInteger peak) {
    doAnswer(
            invocation -> {
              peak.accumulateAndGet(running.incrementAndGet(), Math::max);
              try {
                Thread.sleep(400);
                return invocation.callRealMethod();
              } finally {
                running.decrementAndGet();
              }
            })
        .when(fileReader)
        .load(any(), any());
  }

  private MockHttpServletResponse preview(long batchId, Cookie cookie) throws Exception {
    return mockMvc
        .perform(authedGet("/api/import-batches/" + batchId + "/preview", cookie))
        .andReturn()
        .getResponse();
  }

  private static List<MockHttpServletResponse> concurrently(
      int count, Callable<MockHttpServletResponse> call) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(count);
    try {
      List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        futures.add(pool.submit(call));
      }
      List<MockHttpServletResponse> responses = new ArrayList<>();
      for (Future<MockHttpServletResponse> future : futures) {
        responses.add(future.get());
      }
      return responses;
    } finally {
      pool.shutdownNow();
    }
  }
}
