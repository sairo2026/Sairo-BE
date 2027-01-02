package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository;
import com.sairo.be.domain.migration.service.ExportGenerationService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

@IntegrationTest
class ExportTaskVisibilityIntegrationTest extends ExportIntegrationTestBase {

  @Autowired private ExportGenerationService generationService;
  @MockitoSpyBean private ExportJobJdbcRepository jobRepository;

  private TestData.Staff owner;
  private TestData.Staff participant;
  private TestData.Staff outsider;

  private void tasks() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    allow(owner.office().getId(), "TASK");
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?,"
            + " '모두 보는 업무', ?, '2027-01-05')",
        owner.office().getId(),
        owner.membership().getId());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/tasks/shared",
                "{\"title\":\"나눠 보는 업무\",\"dueDate\":\"2027-01-05\","
                    + "\"participantMembershipIds\":["
                    + participant.membership().getId()
                    + "]}",
                cookieOf(owner)))
        .andExpect(status().isCreated());
    jdbcTemplate.update(
        "UPDATE task SET task_kind = 'SITE_VISIT', importance = 1 WHERE title = '나눠 보는 업무'");
  }

  private String csv(Map<String, byte[]> files) {
    return new String(files.get("data/task.csv"), StandardCharsets.UTF_8);
  }

  private void assertRows(long exportId, int rows) {
    var files = unzipExport(exportId);
    assertThat(csv(files)).contains("모두 보는 업무");
    if (rows == 2) {
      assertThat(csv(files)).contains("나눠 보는 업무", "SITE_VISIT");
    } else {
      assertThat(csv(files)).doesNotContain("나눠 보는 업무", "SITE_VISIT");
    }
    assertThat(csv(files).lines()).hasSize(rows + 1);
  }

  private long pending(TestData.Staff staff) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO export_job (office_id, created_by_membership_id, scope, table_codes, status,"
            + " file_expires_at, recheck_permission, created_at, updated_at) VALUES (?, ?,"
            + " 'TABLES', '[\"TASK\"]'::jsonb, 'PENDING', now() + interval '24 hours', true,"
            + " now(), now()) RETURNING id",
        Long.class,
        staff.office().getId(),
        staff.membership().getId());
  }

  private void demoteOwner() {
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'AGENT' WHERE id = ?", owner.membership().getId());
  }

  @Test
  void 공유_업무는_대표와_참여자의_파일에만_나온다() throws Exception {
    tasks();

    assertRows(createExport(cookieOf(owner), tablesBody("TASK")), 2);
    assertRows(createExport(cookieOf(participant), tablesBody("TASK")), 2);
    long hidden = createExport(cookieOf(outsider), tablesBody("TASK"));
    assertRows(hidden, 1);
    assertThat(
            AuthFlowSupport.json(
                    mockMvc
                        .perform(authedGet("/api/tasks?status=TODO", cookieOf(outsider)))
                        .andExpect(status().isOk())
                        .andReturn())
                .get("items"))
        .hasSize(1);

    Cookie cookie = cookieOf(owner);
    grantStepUp(cookie);
    long full = createExport(cookie, "{\"scope\":\"FULL\"}");
    assertRows(full, 2);
    assertThat(new String(unzipExport(full).get("manifest.json"), StandardCharsets.UTF_8))
        .containsPattern("\"data/task.csv\" : 2");
  }

  @Test
  void 파일을_만들기_전에_대표가_아니게_되면_볼_수_있는_업무만_넣는다() throws Exception {
    tasks();
    jdbcTemplate.update(
        "DELETE FROM work_share WHERE membership_id = ?", owner.membership().getId());
    jdbcTemplate.update(
        "UPDATE work_share SET shared_by_membership_id = ?", participant.membership().getId());
    jdbcTemplate.update(
        "UPDATE task SET assignee_membership_id = ?", participant.membership().getId());
    long exportId = pending(owner);
    demoteOwner();

    generationService.generate(exportId);

    assertRows(exportId, 1);
  }

  @Test
  void 파일을_만드는_동안_대표가_아니게_되면_모든_업무가_든_파일을_남기지_않는다() throws Exception {
    tasks();
    long exportId = pending(owner);
    demoteOwner();
    ExportJobJdbcRepository jobs = AopTestUtils.getUltimateTargetObject(jobRepository);
    doReturn(Optional.of("OWNER"), Optional.of("OWNER"))
        .doCallRealMethod()
        .when(jobs)
        .activeRole(anyLong(), anyLong(), eq(false));

    generationService.generate(exportId);

    assertThat(exportStatus(exportId)).isEqualTo("FAILED");
    assertThat(exportKey(exportId)).isNull();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM export_job WHERE id = ?", String.class, exportId))
        .isEqualTo(ExportGenerationService.REVOKED_REASON);
  }
}
