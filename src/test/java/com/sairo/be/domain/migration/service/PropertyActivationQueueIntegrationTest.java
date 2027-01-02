package com.sairo.be.domain.migration.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.migration.import-executor=async",
      "sairo.property-activation.enabled=true",
      "sairo.property-activation.part-size=2"
    })
class PropertyActivationQueueIntegrationTest extends ImportIntegrationTestBase {

  private static final String URL = "/api/property-activations";

  private JsonNode json(Cookie cookie, String url) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn());
  }

  @Test
  void 실제_작업_줄에서는_작은_작업이_연결_수보다_많아도_끝까지_이어_가고_결과를_나눠_읽는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        readyPropertyBatch(
            cookie,
            IntStream.rangeClosed(1, 45)
                .mapToObj(i -> "가-" + i + ",가" + i + ",,,,,,")
                .toArray(String[]::new));
    executeBatch(cookie, batch);
    await().atMost(Duration.ofSeconds(25)).until(() -> "COMPLETED".equals(batchStatus(batch)));

    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            URL,
                            "{\"scope\":{\"type\":\"IMPORT_BATCH\",\"batchId\":" + batch + "}}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("activationId")
            .longValue();
    await()
        .atMost(Duration.ofSeconds(25))
        .until(() -> "COMPLETED".equals(json(cookie, URL + "/" + id).get("status").asString()));

    JsonNode done = json(cookie, URL + "/" + id);
    assertThat(done.get("total").intValue()).isEqualTo(45);
    assertThat(done.get("failed").intValue()).isEqualTo(45);
    assertThat(count("bulk_job")).isEqualTo(23);

    String url = URL + "/" + id + "/items?result=FAILED&reason=ADDRESS_REQUIRED&size=";
    JsonNode first = json(cookie, url + 25);
    assertThat(first.get("items")).hasSize(25);
    JsonNode rest = json(cookie, url + 25 + "&cursor=" + first.get("nextCursor").asString());
    assertThat(rest.get("items")).hasSize(20);
    assertThat(rest.get("nextCursor").isNull()).isTrue();
    List<Long> seen = new ArrayList<>();
    first.get("items").forEach(row -> seen.add(row.get("propertyId").longValue()));
    rest.get("items").forEach(row -> seen.add(row.get("propertyId").longValue()));
    assertThat(seen)
        .containsExactlyInAnyOrderElementsOf(
            jdbcTemplate.queryForList("SELECT id FROM property", Long.class));
    assertError(mockMvc.perform(authedGet(url + 20, cookie)), ErrorCode.INVALID_REQUEST);
  }
}
