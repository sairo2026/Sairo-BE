package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.migration.import-executor=async",
      "spring.datasource.hikari.maximum-pool-size=5",
      "spring.datasource.hikari.minimum-idle=5",
      "spring.datasource.hikari.connection-timeout=4000"
    })
class ImportSessionBurstIntegrationTest extends ImportIntegrationTestBase {

  private static final int REQUESTS = 10;
  private static final String SESSIONS = "/api/import-sessions";

  private record Ready(Cookie cookie, long sessionId, String files) {}

  private Ready ready(int index) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long sessionId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs(SESSIONS, "{\"name\":\"합성 묶음\"}", cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    long batchId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        multipart("/api/import-batches")
                            .file(
                                new MockMultipartFile(
                                    "file",
                                    "자료.csv",
                                    "application/octet-stream",
                                    customerCsv("C-" + index + ",가람,,,")))
                            .param("targetType", "CUSTOMER")
                            .param("sessionId", String.valueOf(sessionId))
                            .cookie(cookie)
                            .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("batchId")
            .longValue();
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    return new Ready(cookie, sessionId, sessionFiles(batchId));
  }

  @Test
  void 여러_사무소가_한꺼번에_묶음을_실행해도_연결을_서로_기다리다_멈추지_않는다() throws Exception {
    List<Ready> sessions = new ArrayList<>();
    for (int index = 0; index < REQUESTS; index++) {
      sessions.add(ready(index));
    }
    CyclicBarrier start = new CyclicBarrier(REQUESTS);
    ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
    try {
      List<Future<Integer>> responses = new ArrayList<>();
      for (Ready session : sessions) {
        responses.add(
            pool.submit(
                () -> {
                  start.await(10, TimeUnit.SECONDS);
                  return mockMvc
                      .perform(
                          jsonPostAs(
                              SESSIONS + "/" + session.sessionId() + "/execute",
                              session.files(),
                              session.cookie()))
                      .andReturn()
                      .getResponse()
                      .getStatus();
                }));
      }
      for (Future<Integer> response : responses) {
        assertThat(response.get(30, TimeUnit.SECONDS)).isEqualTo(200);
      }
    } finally {
      pool.shutdownNow();
    }

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (running() > 0 && System.nanoTime() < deadline) {
      Thread.sleep(200);
    }
    assertThat(running()).isZero();
    assertThat(count("customer")).isEqualTo(REQUESTS);
  }

  private long running() {
    Long count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM import_session WHERE status = 'RUNNING'", Long.class);
    return count == null ? -1 : count;
  }
}
