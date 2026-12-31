package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportLoadedData;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportRowResultIntegrationTest extends ImportIntegrationTestBase {

  private JsonNode rows(Cookie cookie, long batchId, String query) throws Exception {
    MvcResult result =
        mockMvc
            .perform(authedGet("/api/import-batches/" + batchId + "/rows" + query, cookie))
            .andExpect(status().isOk())
            .andReturn();
    return AuthFlowSupport.json(result);
  }

  private long executedWithFailure(Cookie cookie) throws Exception {
    long batchId =
        readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,김철수,,이메일아님,", "C-3,이영희,,,", "C-4,,,,");
    executeBatch(cookie, batchId);
    return batchId;
  }

  @Test
  void 성공과_실패를_나누어_줄_번호_원인_고치는_방법을_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = executedWithFailure(cookie);

    JsonNode all = rows(cookie, batchId, "");
    assertThat(all.get("summary").get("succeeded").asInt()).isEqualTo(2);
    assertThat(all.get("summary").get("failed").asInt()).isEqualTo(2);
    assertThat(all.get("totalElements").asInt()).isEqualTo(4);

    JsonNode succeeded = rows(cookie, batchId, "?outcome=SUCCEEDED");
    assertThat(succeeded.get("rows")).hasSize(2);
    assertThat(succeeded.get("rows").get(0).get("rowNumber").asInt()).isEqualTo(2);
    assertThat(succeeded.get("rows").get(0).get("label").asString()).isEqualTo("홍길동");
    assertThat(succeeded.get("rows").get(0).get("targetId").isNull()).isFalse();

    JsonNode failed = rows(cookie, batchId, "?outcome=FAILED");
    assertThat(failed.get("rows")).hasSize(2);
    JsonNode emailRow = failed.get("rows").get(0);
    assertThat(emailRow.get("rowNumber").asInt()).isEqualTo(3);
    assertThat(emailRow.get("issues").get(0).get("code").asString())
        .isEqualTo("INVALID_EMAIL_FORMAT");
    assertThat(emailRow.get("issues").get(0).get("fieldLabel").asString()).isEqualTo("이메일");
    assertThat(emailRow.get("issues").get(0).get("fix").asString()).contains("name@example.com");
    assertThat(emailRow.get("issues").get(0).get("correctable").asBoolean()).isTrue();
    JsonNode nameRow = failed.get("rows").get(1);
    assertThat(nameRow.get("issues").get(0).get("code").asString())
        .isEqualTo("REQUIRED_VALUE_MISSING");
    assertThat(nameRow.get("issues").get(0).get("fix").asString()).contains("고객명");
  }

  @Test
  void 앱에서_고친_뒤_실패한_줄만_다시_처리하면_중복_없이_성공한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = executedWithFailure(cookie);
    String base = "/api/import-batches/" + batchId;

    MvcResult corrected =
        mockMvc
            .perform(
                jsonPutAs(
                    base + "/rows/3/correction",
                    "{\"values\":{\"customerEmail\":\"fixed@example.com\"}}",
                    cookie,
                    null))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode row = AuthFlowSupport.json(corrected);
    assertThat(row.get("readyToRetry").asBoolean()).isTrue();
    assertThat(row.get("issues")).isEmpty();

    mockMvc
        .perform(
            jsonPutAs(
                base + "/rows/5/correction",
                "{\"values\":{\"customerName\":\"박민수\"}}",
                cookie,
                null))
        .andExpect(status().isOk());
    mockMvc.perform(jsonPostAs(base + "/retry-failed", "", cookie)).andExpect(status().isOk());

    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(4);
    assertThat(detail.get("counts").get("failed").asInt()).isZero();
    assertThat(count("customer")).isEqualTo(4);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT email FROM customer WHERE name = '김철수'", String.class))
        .isEqualTo("fixed@example.com");

    mockMvc.perform(jsonPostAs(base + "/retry-failed", "", cookie));
    assertThat(count("customer")).isEqualTo(4);
  }

  @Test
  void 원본_번호가_빈_줄은_자동_번호로_저장되고_실패만_다시_처리해도_중복이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, ",홍길동,,,", ",김철수,,이메일아님,");
    executeBatch(cookie, batchId);
    String base = "/api/import-batches/" + batchId;

    assertThat(count("customer")).isEqualTo(1);
    JsonNode succeeded = rows(cookie, batchId, "?outcome=SUCCEEDED");
    assertThat(succeeded.get("rows").get(0).get("sourceId").isNull()).isTrue();
    assertThat(succeeded.get("rows").get(0).get("targetId").isNull()).isFalse();

    mockMvc
        .perform(
            jsonPutAs(
                base + "/rows/3/correction",
                "{\"values\":{\"customerEmail\":\"fixed@example.com\"}}",
                cookie,
                null))
        .andExpect(status().isOk());
    mockMvc.perform(jsonPostAs(base + "/retry-failed", "", cookie)).andExpect(status().isOk());
    mockMvc.perform(jsonPostAs(base + "/retry-failed", "", cookie));

    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(2);
    assertThat(detail.get("counts").get("failed").asInt()).isZero();
    assertThat(count("customer")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM import_record_link WHERE source_id LIKE 'SAIRO-AUTO-%'",
                Integer.class))
        .isEqualTo(2);
  }

  @Test
  void 고쳐도_틀리면_계속_실패로_남고_원인이_갱신된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = executedWithFailure(cookie);

    MvcResult result =
        mockMvc
            .perform(
                jsonPutAs(
                    "/api/import-batches/" + batchId + "/rows/3/correction",
                    "{\"values\":{\"customerEmail\":\"또틀림\"}}",
                    cookie,
                    null))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode row = AuthFlowSupport.json(result);
    assertThat(row.get("readyToRetry").asBoolean()).isFalse();
    assertThat(row.get("issues").get(0).get("code").asString()).isEqualTo("INVALID_EMAIL_FORMAT");
  }

  @Test
  void 실패가_아닌_줄과_연결하지_않은_항목과_상태를_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = executedWithFailure(cookie);
    String url = "/api/import-batches/" + batchId + "/rows/";

    assertError(
        mockMvc.perform(
            jsonPutAs(url + "2/correction", "{\"values\":{\"customerName\":\"가\"}}", cookie, null)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(
            jsonPutAs(url + "3/correction", "{\"values\":{\"nothing\":\"가\"}}", cookie, null)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(jsonPutAs(url + "3/correction", "{\"values\":{}}", cookie, null)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                url + "99/correction", "{\"values\":{\"customerName\":\"가\"}}", cookie, null)),
        ErrorCode.RESOURCE_NOT_FOUND);
    long uploaded = uploadCustomers(cookie, "C-9,최,,,");
    assertError(
        mockMvc.perform(authedGet("/api/import-batches/" + uploaded + "/rows", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(authedGet("/api/import-batches/" + batchId + "/rows?size=101", cookie)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(authedGet("/api/import-batches/" + batchId + "/rows?outcome=X", cookie)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 실패한_줄_CSV는_원본_열에_원인을_붙이고_수식을_무력화한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,=cmd|x,,이메일아님,\"메모,쉼표\"");
    executeBatch(cookie, batchId);

    MvcResult result =
        mockMvc
            .perform(authedGet("/api/import-batches/" + batchId + "/failed-rows.csv", cookie))
            .andExpect(status().isOk())
            .andReturn();
    String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    assertThat(body).startsWith("﻿원본 행 번호,고객번호,성명");
    assertThat(body).contains("실패 원인,고치는 방법");
    assertThat(body).contains("3,C-2,'=cmd|x");
    assertThat(body).contains("\"메모,쉼표\"");
    assertThat(body).contains("이메일 형식이 올바르지 않습니다.");
    assertThat(body).doesNotContain("홍길동");
  }

  @ParameterizedTest
  @ValueSource(ints = {98, 100})
  void 재업로드용_CSV는_보조_열과_같은_업무_열까지_보존하고_바로_고쳐_올릴_수_있다(int width) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    StringBuilder names = new StringBuilder("원본 행 번호," + CUSTOMER_HEADER + ",");
    for (int index = 0; index < width - 8; index++) {
      names.append("기타").append(index).append(',');
    }
    String columns = names + "실패 원인,고치는 방법";
    String failed = "A-2,C-2,실패고객,,이메일아님,메모," + ",".repeat(width - 8) + "급매,재확인";
    long batchId =
        uploadBatch(cookie, "처음.csv", csvWith(columns, "A-1,C-1,성공고객,,,", failed), "CUSTOMER");
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    executeBatch(cookie, batchId);

    String url = "/api/import-batches/" + batchId + "/failed-rows.csv?retry=true";
    String retry =
        mockMvc
            .perform(authedGet(url, cookie))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn()
            .getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    assertThat(retry).isEqualTo("\uFEFF" + columns + "\r\n" + failed + "\r\n");
    byte[] fixed = retry.replace("이메일아님", "fixed@example.com").getBytes(StandardCharsets.UTF_8);
    long second = uploadBatch(cookie, "재업로드.csv", fixed, "CUSTOMER");
    confirmMapping(cookie, second, CUSTOMER_MAPPING);
    mockMvc
        .perform(authedGet("/api/import-batches/" + second + "/preview", cookie))
        .andExpect(status().isOk());
    executeBatch(cookie, second);
    assertThat(rows(cookie, second, "").get("summary").get("succeeded").asInt()).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE email = 'fixed@example.com'", String.class))
        .contains("A-2", "급매", "재확인");
  }

  @Test
  void 실패행만_재업로드할_때_수식과_원본번호를_보존하고_민감한_열은_가린다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String columns = CUSTOMER_HEADER + ",=분류,계좌번호";
    byte[] source = csvWith(columns, "0006,합성성공,,,,,", "0007,합성실패,,오류,\"=SUM(1,2)\",0,가림대상");
    long batch = uploadBatch(cookie, "source.csv", source, "CUSTOMER");
    confirmMapping(cookie, batch, CUSTOMER_MAPPING);
    executeBatch(cookie, batch);

    String url = "/api/import-batches/" + batch + "/failed-rows.csv?retry=true";
    byte[] csv =
        mockMvc
            .perform(authedGet(url, cookie))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    String text = new String(csv, StandardCharsets.UTF_8);
    assertThat(text).contains(",'=분류,", "\"'=SUM(1,2)\"").doesNotContain("0006", "합성성공", "가림대상");
    var sheet = SpreadsheetParser.parse(csv, "retry.csv", "Sheet1").find("Sheet1").orElseThrow();
    assertThat(sheet.headers()).containsExactly(columns.split(","));
    assertThat(sheet.rows()).hasSize(1);
    assertThat(sheet.rows().getFirst().cells())
        .containsExactly(
            "0007", "합성실패", null, "오류", "=SUM(1,2)", "0", ImportLoadedData.HIDDEN_VALUE);

    byte[] fixed = text.replace(",오류,", ",,").getBytes(StandardCharsets.UTF_8);
    long second = uploadBatch(cookie, "fixed.csv", fixed, "CUSTOMER");
    confirmMapping(cookie, second, CUSTOMER_MAPPING);
    executeBatch(cookie, second);
    assertThat(detail(cookie, second).get("counts").get("succeeded").asInt()).isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT c.memo FROM customer c
                JOIN import_record_link l ON l.office_id = c.office_id AND l.target_entity_id = c.id
                JOIN import_batch b ON b.office_id = l.office_id
                  AND b.source_system = l.source_system
                WHERE b.id = ? AND l.batch_id = ? AND l.source_id = '0007'
                  AND l.target_entity_type = 'CUSTOMER'
                """,
                String.class,
                batch,
                second))
        .contains("=SUM(1,2)")
        .doesNotContain("가림대상", ImportLoadedData.HIDDEN_VALUE);
  }

  @Test
  void 권한과_다른_사무소_경계를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long batchId = executedWithFailure(cookieOf(owner));
    String url = "/api/import-batches/" + batchId + "/rows";

    assertError(mockMvc.perform(authedGet(url, cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(authedGet(url, cookieOf(agent))), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(authedGet(url, null)), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 다른_사무소는_실패한_줄을_고칠_수_없고_줄_결과도_그대로다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long batchId = executedWithFailure(cookieOf(owner));
    String snapshot =
        "SELECT result || ':' || coalesce(failure_reason, '-') || ':'"
            + " || coalesce(corrected_values::text, '-') || ':' || updated_at::text"
            + " FROM import_row_result WHERE batch_id = ? AND source_row_number = 3";
    String before = jdbcTemplate.queryForObject(snapshot, String.class, batchId);

    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/import-batches/" + batchId + "/rows/3/correction",
                "{\"values\":{\"customerEmail\":\"intruder@example.com\"}}",
                cookieOf(other),
                null)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(jdbcTemplate.queryForObject(snapshot, String.class, batchId)).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "?retry=true"})
  void 실패_원본_CSV는_세_사무소와_역할을_구분하고_캐시를_막는다(String query) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var ownerB = newStaff(OfficeMembershipRole.OWNER);
    var ownerC = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie cookie = cookieOf(owner);
    long batchId = executedWithFailure(cookie);
    String url = "/api/import-batches/" + batchId + "/failed-rows.csv" + query;

    var ownResponse =
        mockMvc
            .perform(authedGet(url, cookie))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn()
            .getResponse();
    assertThat(ownResponse.getContentAsString(StandardCharsets.UTF_8)).contains("C-2", "김철수");
    for (var other : java.util.List.of(ownerB, ownerC)) {
      assertError(mockMvc.perform(authedGet(url, cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(mockMvc.perform(authedGet(url, cookieOf(agent))), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(authedGet(url, cookieOf(deputy))), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(url, null)), ErrorCode.UNAUTHENTICATED);
  }
}
