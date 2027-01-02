package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ExportGenerationService;
import com.sairo.be.domain.migration.service.ExportTables;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ExportControlIntegrationTest extends ExportIntegrationTestBase {

  private static final Map<String, Set<String>> INTERNAL_COLUMNS =
      Map.ofEntries(
          Map.entry("property", Set.of("office_id", "version")),
          Map.entry("property_category", Set.of("office_id")),
          Map.entry("property_custom_field_definition", Set.of("office_id")),
          Map.entry("visit_candidate_property", Set.of("office_id", "property_office_id")),
          Map.entry("property_owner_occupant", Set.of("office_id")),
          Map.entry("property_photo", Set.of("object_key")),
          Map.entry("customer", Set.of("office_id", "version", "has_role_relation")),
          Map.entry("customer_consultation", Set.of("version")),
          Map.entry("customer_property_interest", Set.of("office_id")),
          Map.entry("customer_inquiry", Set.of("office_id", "version")),
          Map.entry("customer_contact_hours", Set.of("office_id", "version")),
          Map.entry(
              "customer_demand_condition",
              Set.of("office_id", "deleted_at", "deleted_by_membership_id")),
          Map.entry(
              "contract",
              Set.of("office_id", "version", "duplicate_excluded_by_membership_id", "imported")),
          Map.entry("contract_document", Set.of("object_key")),
          Map.entry("task", Set.of("office_id", "version", "source_type", "source_id")),
          Map.entry("visit_coordination", Set.of("office_id", "version", "reschedule_approval_id")),
          Map.entry("visit_schedule_item", Set.of("office_id", "confirmed_request_id")));

  @Autowired private ExportGenerationService generationService;

  private long pending(TestData.Staff staff, String tables) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO export_job (office_id, created_by_membership_id, scope, table_codes,"
                + " status, file_expires_at, recheck_permission, created_at, updated_at)"
                + " VALUES (?, ?, 'TABLES', ?::jsonb, 'PENDING', now() + interval '24 hours',"
                + " true, now(), now()) RETURNING id",
            Long.class,
            staff.office().getId(),
            staff.membership().getId(),
            tables);
    return id == null ? -1 : id;
  }

  private List<String> actions(long exportId) {
    return jdbcTemplate.queryForList(
        "SELECT action FROM export_audit_event WHERE export_job_id = ? ORDER BY id",
        String.class,
        exportId);
  }

  @Test
  void 내보내는_열은_모두_실제로_있고_빠진_열은_내부용으로_정한_것뿐이다() {
    for (ExportTables table : ExportTables.values()) {
      for (ExportTables.Source source : table.sources()) {
        Set<String> actual =
            new HashSet<>(
                jdbcTemplate.queryForList(
                    "SELECT column_name FROM information_schema.columns WHERE table_schema ="
                        + " 'public' AND table_name = ?",
                    String.class,
                    source.table()));
        assertThat(actual).as(source.table()).containsAll(source.columns());
        actual.removeAll(source.columns());
        assertThat(actual)
            .as(source.table())
            .isEqualTo(INTERNAL_COLUMNS.getOrDefault(source.table(), Set.of()));
      }
    }
  }

  @Test
  void 내보내는_열은_표에_있는_순서라_새_열은_맨_뒤에_붙는다() {
    for (ExportTables table : ExportTables.values()) {
      for (ExportTables.Source source : table.sources()) {
        List<String> ordered =
            new ArrayList<>(
                jdbcTemplate.queryForList(
                    "SELECT column_name FROM information_schema.columns WHERE table_schema ="
                        + " 'public' AND table_name = ? ORDER BY ordinal_position",
                    String.class,
                    source.table()));
        ordered.retainAll(source.columns());
        assertThat(source.columns()).as(source.table()).isEqualTo(ordered);
      }
    }
  }

  @Test
  void 기간을_보내면_그_기간에_등록한_자료만_내보낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    long membershipId = owner.membership().getId();
    long before = insertCustomer(officeId, membershipId, "합성이전");
    long first = insertCustomer(officeId, membershipId, "합성첫날");
    long last = insertCustomer(officeId, membershipId, "합성끝날");
    long after = insertCustomer(officeId, membershipId, "합성이후");
    Map.of(
            before, "2026-09-30 23:59:59+09",
            first, "2026-10-01 00:00:00+09",
            last, "2026-10-31 23:59:59+09",
            after, "2026-11-01 00:00:00+09")
        .forEach(
            (id, at) ->
                jdbcTemplate.update(
                    "UPDATE customer SET created_at = ?::timestamptz WHERE id = ?", at, id));

    long exportId =
        createExport(
            cookie,
            "{\"scope\":\"TABLES\",\"tables\":[\"CUSTOMER\"],\"from\":\"2026-10-01\","
                + "\"to\":\"2026-10-31\"}");

    String csv = new String(unzipExport(exportId).get("data/customer.csv"), StandardCharsets.UTF_8);
    assertThat(csv).contains("합성첫날", "합성끝날").doesNotContain("합성이전", "합성이후", "office_id");
    getExport(cookie, exportId)
        .andExpect(jsonPath("$.from").value("2026-10-01"))
        .andExpect(jsonPath("$.to").value("2026-10-31"))
        .andExpect(jsonPath("$.tables", contains("CUSTOMER")));
    for (String body :
        List.of(
            "{\"scope\":\"FULL\",\"from\":\"2026-10-01\"}",
            "{\"scope\":\"TABLES\",\"tables\":[\"TASK\"],\"from\":\"2026-13-01\"}",
            "{\"scope\":\"TABLES\",\"tables\":[\"TASK\"],\"from\":\"2026-10-02\","
                + "\"to\":\"2026-10-01\"}")) {
      assertError(postExport(cookie, body), ErrorCode.INVALID_REQUEST);
    }
  }

  @Test
  void 만들기_전에_취소하면_파일을_만들지_않고_다시_만들기는_하나만_생긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long exportId = pending(owner, "[\"TASK\"]");
    String url = "/api/exports/" + exportId;
    assertError(
        mockMvc.perform(jsonPostAs(url + "/retry", "", cookie)), ErrorCode.INVALID_TRANSITION);
    for (String action : List.of("/cancel", "/retry")) {
      assertError(mockMvc.perform(jsonPostAs(url + action, "", agent)), ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPostAs(url + action, "", foreign)), ErrorCode.RESOURCE_NOT_FOUND);
    }
    mockMvc
        .perform(authedGet("/api/exports/summary", cookie))
        .andExpect(jsonPath("$.inProgress").value(1))
        .andExpect(jsonPath("$.lastCompletedAt").doesNotExist());

    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(jsonPostAs(url + "/cancel", "", cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.status").value("CANCELLED"))
          .andExpect(jsonPath("$.retryable").value(true));
    }
    generationService.generate(exportId);
    assertThat(exportStatus(exportId)).isEqualTo("CANCELLED");
    assertThat(actions(exportId)).containsExactly("CANCELLED");

    long retried = 0;
    for (int i = 0; i < 2; i++) {
      long id =
          body(mockMvc
                  .perform(jsonPostAs(url + "/retry", "", cookie))
                  .andExpect(status().isCreated()))
              .get("exportId")
              .longValue();
      assertThat(retried == 0 || retried == id).isTrue();
      retried = id;
    }
    assertThat(retried).isNotEqualTo(exportId);
    assertThat(count("export_job")).isEqualTo(2);
    assertThat(exportStatus(retried)).isEqualTo("COMPLETED");
    assertError(
        mockMvc.perform(jsonPostAs("/api/exports/" + retried + "/cancel", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(authedGet("/api/exports/summary", cookie))
        .andExpect(jsonPath("$.inProgress").value(0))
        .andExpect(jsonPath("$.lastCompletedAt").exists());
  }

  @Test
  void 기다리는_동안_허용_표나_소속이_바뀌면_파일을_만들지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    allow(owner.office().getId(), "TASK");
    long revoked = pending(agent, "[\"TASK\"]");
    allow(owner.office().getId());
    generationService.generate(revoked);
    allow(owner.office().getId(), "TASK");
    long suspended = pending(agent, "[\"TASK\"]");
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED' WHERE id = ?",
        agent.membership().getId());
    generationService.generate(suspended);

    for (long exportId : new long[] {revoked, suspended}) {
      assertThat(exportStatus(exportId)).isEqualTo("FAILED");
      assertThat(exportKey(exportId)).isNull();
      assertThat(actions(exportId)).containsExactly("PERMISSION_REVOKED");
      getExport(cookieOf(owner), exportId)
          .andExpect(jsonPath("$.failureReason").value(ExportGenerationService.REVOKED_REASON));
    }
  }

  @Test
  void 멈춘_생성은_시간이_지나야_이어받고_세_번을_넘으면_실패로_끝낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long exportId = pending(owner, "[\"TASK\"]");
    jdbcTemplate.update(
        "UPDATE export_job SET worked_at = now(), run_token = 1 WHERE id = ?", exportId);
    assertThat(generationService.generatePending()).isZero();
    jdbcTemplate.update(
        "UPDATE export_job SET worked_at = now() - interval '6 minutes' WHERE id = ?", exportId);
    assertThat(generationService.generatePending()).isEqualTo(1);
    assertThat(exportStatus(exportId)).isEqualTo("COMPLETED");

    long exhausted = pending(owner, "[\"TASK\"]");
    jdbcTemplate.update(
        "UPDATE export_job SET worked_at = now() - interval '6 minutes', run_token = 3"
            + " WHERE id = ?",
        exhausted);
    generationService.generatePending();
    assertThat(exportStatus(exhausted)).isEqualTo("FAILED");
  }

  @Test
  void 요청부터_삭제까지_기록을_대표만_보고_주소_발급은_10분에_한_번만_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long exportId = createExport(cookie, tablesBody("TASK"));
    getExport(cookie, exportId).andExpect(status().isOk());
    getExport(cookie, exportId).andExpect(status().isOk());
    expireExport(exportId);
    generationService.purgeExpired();

    String url = "/api/exports/" + exportId + "/events";
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath(
                "$.items[*].action",
                contains("REQUESTED", "COMPLETED", "DOWNLOAD_ISSUED", "FILE_DELETED")))
        .andExpect(jsonPath("$.items[0].actorMembershipId").value(owner.membership().getId()));
    assertError(mockMvc.perform(authedGet(url, cookieOf(agent))), ErrorCode.FORBIDDEN);
  }

  @Test
  void 대표에서_내려온_직원은_남은_로그인으로_내보내기를_보거나_만들_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long exportId = createExport(cookie, tablesBody("PROPERTY"));
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'AGENT' WHERE id = ?", owner.membership().getId());

    assertError(getExport(cookie, exportId), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet("/api/exports", cookie)), ErrorCode.FORBIDDEN);
    assertError(postExport(cookie, tablesBody("PROPERTY")), ErrorCode.FORBIDDEN);
  }
}
