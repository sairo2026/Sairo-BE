package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.migration.relation-recovery-enabled=true")
class ImportRelationIntegrationTest extends ImportIntegrationTestBase {
  private static final String ROOT = "/api/import-relations";
  private static final String ROW =
      """
      {"sourceSystem":"양셀","relationSourceId":"0009","propertySourceId":"0017",
       "customerSourceId":"0011","role":"OWNER","startDate":"2024-01-01","endDate":"2024-05-01"}
      """;

  @Autowired private PlatformTransactionManager transactionManager;

  private void bringBack(Cookie cookie) throws Exception {
    executeBatch(cookie, readyCustomerBatch(cookie, "0011,합성고객,,,", "0012,다른합성고객,,,"));
    executeBatch(cookie, readyPropertyBatch(cookie, "0017,합성매물,합성위치,,,,,", "0018,합성초안,,,,,,"));
  }

  private ResultActions preview(Cookie cookie, String row) throws Exception {
    return mockMvc.perform(jsonPostAs(ROOT + "/preview", row, cookie));
  }

  private JsonNode ok(ResultActions result) throws Exception {
    return AuthFlowSupport.json(result.andExpect(status().isOk()).andReturn());
  }

  private ResultActions confirm(Cookie cookie, String row, JsonNode ticket, boolean confirmed)
      throws Exception {
    String body =
        """
        {"relation":%s,"previewToken":"%s","confirm":%s}
        """
            .formatted(row, ticket.get("previewToken").asString(), confirmed);
    return mockMvc.perform(
        jsonPostAs(ROOT + "/confirm", body, cookie)
            .header("If-Match", ticket.get("customerVersion").longValue()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 고객과_매물의_담당을_함께_바꾸는_동안_관계를_복원해도_서로_기다리다_멈추지_않는다(boolean confirming) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long agent = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    bringBack(cookie);
    var ticket = ok(preview(cookie, ROW));
    String reassign =
        """
        {"toMembershipId":%d,"items":[
          {"targetType":"PROPERTY","targetId":%d,"version":%d},
          {"targetType":"CUSTOMER","targetId":%d,"version":%d}]}
        """
            .formatted(
                agent,
                ticket.get("propertyId").longValue(),
                ticket.get("propertyVersion").longValue(),
                ticket.get("customerId").longValue(),
                ticket.get("customerVersion").longValue());
    var pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<Integer>> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.queryForList(
                        "SELECT id FROM customer WHERE id = ? FOR UPDATE",
                        ticket.get("customerId").longValue());
                    var change =
                        pool.submit(
                            () ->
                                statusOf(
                                    mockMvc.perform(
                                        jsonPostAs("/api/work/reassign", reassign, cookie)
                                            .header("Idempotency-Key", "relation-reassign"))));
                    awaitWaiting(1);
                    var relation =
                        pool.submit(
                            () ->
                                statusOf(
                                    confirming
                                        ? confirm(cookie, ROW, ticket, true)
                                        : preview(cookie, ROW)));
                    awaitWaiting(2);
                    return List.of(change, relation);
                  });
      assertThat(running.get(0).get(60, TimeUnit.SECONDS)).isEqualTo(200);
      assertThat(running.get(1).get(60, TimeUnit.SECONDS)).isEqualTo(confirming ? 409 : 200);
    } finally {
      pool.shutdownNow();
    }
    assertThat(relationCount()).isZero();
    assertThat(ok(confirm(cookie, ROW, ok(preview(cookie, ROW)), true)).get("status").asString())
        .isEqualTo("RESTORED");
  }

  private static int statusOf(ResultActions result) {
    return result.andReturn().getResponse().getStatus();
  }

  private void awaitWaiting(int sessions) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting; i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT count(DISTINCT pid) >= ? FROM pg_locks WHERE NOT granted",
                  Boolean.class,
                  sessions));
    }
    assertThat(waiting).isTrue();
  }

  private long relationCount() {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM property_owner_occupant", Long.class);
  }

  @Test
  void 미리보기와_확정은_대표만_허용하며_동일한_키가_있는_다른_사무소의_미리보기는_쓸_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    Cookie employee = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    bringBack(cookie);
    var ticket = ok(preview(cookie, ROW));
    assertThat(ticket.get("status").asString()).isEqualTo("READY");
    assertThat(ticket.toString()).doesNotContain("합성고객", "합성매물", "합성위치");
    assertError(preview(employee, ROW), ErrorCode.FORBIDDEN);
    assertError(confirm(employee, ROW, ticket, true), ErrorCode.FORBIDDEN);
    assertError(preview(other, ROW), ErrorCode.RESOURCE_NOT_FOUND);
    bringBack(other);
    assertError(confirm(other, ROW, ticket, true), ErrorCode.INVALID_REQUEST);
    assertError(confirm(cookie, ROW, ticket, false), ErrorCode.INVALID_REQUEST);
    assertError(
        confirm(cookie, ROW.replace("0011", "0012"), ticket, true), ErrorCode.INVALID_REQUEST);
    assertError(
        confirm(cookie, ROW.replace("OWNER", "OCCUPANT"), ticket, true), ErrorCode.INVALID_REQUEST);
    assertThat(relationCount()).isZero();
  }

  @Test
  void 누락된_키와_추정_연결_및_다른_출처와_초안_역전기간을_거절한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    bringBack(cookie);
    for (String bad :
        List.of(
            ROW.replace("0011", ""),
            ROW.replace("0009", ""),
            ROW.replace("0017", "SAIRO-AUTO-17"),
            ROW.replace("OWNER", "TENANT"),
            ROW.replace("2024-05-01", "2024-02-31"),
            ROW.replace("}", ",\"name\":\"합성고객\"}"),
            ROW.replace("}", ",\"confirmedByMembershipId\":1}"))) {
      assertError(preview(cookie, bad), ErrorCode.INVALID_REQUEST);
    }
    for (String absent :
        List.of(ROW.replace("0011", "11"), ROW.replace("0017", "17"), ROW.replace("양셀", "다른출처"))) {
      assertError(preview(cookie, absent), ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(preview(cookie, ROW.replace("0017", "0018")), ErrorCode.INCOMPLETE_FOR_ACTIVATION);
    assertError(preview(cookie, ROW.replace("2024-05-01", "2023-05-01")), ErrorCode.INVALID_RANGE);
    assertThat(relationCount()).isZero();
  }

  @Test
  void 종료된_관계의_기간과_실제_확인자를_남기고_재전송과_재반입은_중복을_만들지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    bringBack(cookie);
    var ticket = ok(preview(cookie, ROW));
    var result = ok(confirm(cookie, ROW, ticket, true));
    assertThat(result.get("status").asString()).isEqualTo("RESTORED");
    assertThat(ok(confirm(cookie, ROW, ticket, true))).isEqualTo(result);
    assertThat(result.get("customerVersion").longValue())
        .isGreaterThan(ticket.get("customerVersion").longValue());
    bringBack(cookie);
    var repeated = ok(preview(cookie, ROW));
    assertThat(repeated.get("status").asString()).isEqualTo("ALREADY_PRESENT");
    assertThat(ok(confirm(cookie, ROW, repeated, true)).get("status").asString())
        .isEqualTo("ALREADY_PRESENT");
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM property_owner_occupant
                 WHERE id = ? AND office_id = ? AND property_id = ? AND customer_id = ?
                   AND role = 'OWNER' AND start_date = DATE '2024-01-01' AND end_date = DATE '2024-05-01'
                   AND confirmed_by_membership_id = ? AND confirmed_at IS NOT NULL
                """,
                Long.class,
                result.get("linkId").longValue(),
                owner.office().getId(),
                ticket.get("propertyId").longValue(),
                ticket.get("customerId").longValue(),
                owner.membership().getId()))
        .isOne();
    assertError(preview(cookie, ROW.replace("0011", "0012")), ErrorCode.INVALID_REQUEST);
    assertError(
        preview(cookie, ROW.replace("0009", "0010").replace("2024-01-01", "2024-05-01")),
        ErrorCode.INVALID_TRANSITION);
    assertThat(relationCount()).isOne();
  }

  @Test
  void 미리보기_뒤_변경된_매물과_고객_및_만료된_확인을_거절한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    bringBack(cookie);
    var first = ok(preview(cookie, ROW));
    jdbcTemplate.update(
        "UPDATE property SET version = version + 1 WHERE id = ?",
        first.get("propertyId").longValue());
    assertError(confirm(cookie, ROW, first, true), ErrorCode.VERSION_CONFLICT);
    var second = ok(preview(cookie, ROW));
    jdbcTemplate.update(
        "UPDATE customer SET version = version + 1 WHERE id = ?",
        second.get("customerId").longValue());
    assertError(confirm(cookie, ROW, second, true), ErrorCode.VERSION_CONFLICT);
    var last = ok(preview(cookie, ROW));
    jdbcTemplate.update(
        "UPDATE idempotency_record SET created_at = created_at - interval '25 hours' WHERE"
            + " operation = 'IMPORT_RELATION_PREVIEW'");
    assertError(confirm(cookie, ROW, last, true), ErrorCode.INVALID_REQUEST);
    assertThat(relationCount()).isZero();
  }
}
