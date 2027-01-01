package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class TaskSliceIntegrationTest extends CustomerIntegrationTestBase {

  private static final String URL = "/api/tasks/slice";

  @Autowired private PlatformTransactionManager transactions;

  private void tasks(TestData.Staff staff, int count) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time) SELECT ?,"
            + " '업무 ' || n, ?, DATE '2027-01-01' + n / 7, CASE WHEN n % 3 = 0 THEN NULL ELSE"
            + " TIME '09:00' + (n % 2) * interval '30 minutes' END FROM generate_series(1, ?) n",
        staff.office().getId(), staff.membership().getId(), count);
  }

  private List<Long> all(String sort, Cookie cookie) throws Exception {
    List<Long> ids = new ArrayList<>();
    String cursor = "null";
    for (int page = 0; page < 5; page++) {
      JsonNode body =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(
                          URL,
                          "{\"criteria\":{\"status\":\"TODO\"},\"sort\":\""
                              + sort
                              + "\",\"size\":25,\"cursor\":"
                              + cursor
                              + "}",
                          cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      body.get("items").forEach(item -> ids.add(item.get("taskId").longValue()));
      if (!body.get("hasNext").booleanValue()) {
        break;
      }
      cursor = "\"" + body.get("nextCursor").asString() + "\"";
    }
    return ids;
  }

  @Test
  void 앞뒤_순서_모두_쪽을_넘겨_한_번씩_읽고_기존_목록과_순서가_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    tasks(owner, 60);
    List<Long> ascending = all("dueDate,asc", cookie);
    assertThat(ascending).hasSize(60).doesNotHaveDuplicates();
    assertThat(all("dueDate,desc", cookie)).containsExactlyElementsOf(ascending.reversed());
    JsonNode offset =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/tasks?status=TODO&size=100", cookie))
                .andExpect(status().isOk())
                .andReturn());
    List<Long> listed = new ArrayList<>();
    offset.get("items").forEach(item -> listed.add(item.get("taskId").longValue()));
    assertThat(ascending).containsExactlyElementsOf(listed);
  }

  @Test
  void 기한_범위와_본인_범위를_지키고_잘못된_조건을_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    tasks(owner, 20);
    tasks(deputy, 1);
    mockMvc
        .perform(
            jsonPostAs(
                URL,
                "{\"criteria\":{\"dueFrom\":\"2027-01-02\",\"dueTo\":\"2027-01-02\"}}",
                cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(7));
    mockMvc
        .perform(jsonPostAs(URL, "{\"criteria\":{}}", cookieOf(deputy)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1));
    mockMvc
        .perform(
            jsonPostAs(
                URL,
                "{\"criteria\":{\"assigneeMembershipId\":" + owner.membership().getId() + "}}",
                cookieOf(deputy)))
        .andExpect(status().isForbidden());
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                URL,
                "{\"criteria\":{\"dueFrom\":\"2027-01-03\",\"dueTo\":\"2027-01-02\"}}",
                cookieOf(owner))),
        "dueTo",
        "OUT_OF_RANGE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(URL, "{\"criteria\":{},\"cursor\":\"D.2027-01-01.0.1\"}", cookieOf(owner))),
        "cursor",
        "INVALID_FORMAT");
  }

  @Test
  void 중요도_순서는_높은_것부터_기한순으로_쪽을_넘겨_한_번씩_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    tasks(owner, 60);
    List<Long> due = all("dueDate,asc", cookie);
    jdbcTemplate.update("UPDATE task SET importance = 1 + id % 3");
    List<Long> expected = new ArrayList<>();
    for (int level = 1; level <= 3; level++) {
      List<Long> same =
          jdbcTemplate.queryForList("SELECT id FROM task WHERE importance = ?", Long.class, level);
      due.stream().filter(same::contains).forEach(expected::add);
    }

    assertThat(all("importance,desc", cookie)).hasSize(60).containsExactlyElementsOf(expected);
    for (String body :
        List.of(
            "{\"criteria\":{\"status\":\"TODO\"},\"sort\":\"importance,asc\"}",
            "{\"criteria\":{\"status\":\"TODO\"},\"sort\":\"importance\"}",
            "{\"criteria\":{},\"sort\":\"importance,desc\"}",
            "{\"criteria\":{\"status\":\"TODO,DONE\"},\"sort\":\"importance,desc\"}",
            "{\"criteria\":{\"status\":\"TODO\",\"view\":\"PERSONAL\"},"
                + "\"sort\":\"importance,desc\"}",
            "{\"criteria\":{\"status\":\"TODO\",\"view\":\"ASSIGNED\"},"
                + "\"sort\":\"importance,desc\"}",
            "{\"criteria\":{\"status\":\"TODO\",\"participantMembershipId\":1},"
                + "\"sort\":\"importance,desc\"}",
            "{\"criteria\":{\"status\":\"TODO\",\"relatedCustomerId\":1},"
                + "\"sort\":\"importance,desc\"}",
            "{\"criteria\":{\"status\":\"TODO\",\"relatedPropertyId\":1},"
                + "\"sort\":\"importance,desc\"}",
            "{\"criteria\":{\"status\":\"TODO\",\"sourceType\":\"MANUAL,VISIT\"},"
                + "\"sort\":\"importance,desc\"}")) {
      assertFieldError(mockMvc.perform(jsonPostAs(URL, body, cookie)), "sort", "NOT_ALLOWED");
    }
    mockMvc
        .perform(
            jsonPostAs(
                URL,
                "{\"criteria\":{\"status\":\"TODO\",\"participantMembershipId\":1},"
                    + "\"sort\":\"dueDate,asc\"}",
                cookie))
        .andExpect(status().isOk());
    for (String cursor : List.of("A.2027-01-01.0.1", "I4.2027-01-01.0.1", "I.2027-01-01.0.1")) {
      assertFieldError(
          mockMvc.perform(
              jsonPostAs(
                  URL,
                  "{\"criteria\":{\"status\":\"TODO\"},\"sort\":\"importance,desc\",\"cursor\":\""
                      + cursor
                      + "\"}",
                  cookie)),
          "cursor",
          "INVALID_FORMAT");
    }
  }

  @Test
  void 끝난_업무와_보통_업무가_많아도_중요도_순서는_한_쪽만큼만_읽는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    tasks(owner, 20_000);
    jdbcTemplate.update(
        "UPDATE task SET status = 'DONE', completed_at = now(), importance = 1 + id % 3 WHERE"
            + " id % 2 = 0");
    jdbcTemplate.update("UPDATE task SET importance = 1 WHERE id % 1000 = 1");
    jdbcTemplate.update("UPDATE task SET importance = 3 WHERE id % 1000 = 3");
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              for (var page :
                  Map.of("null", 25, "\"I2.2027-06-01.0.1\"", 25, "\"I3.2027-01-01.0.1\"", 20)
                      .entrySet()) {
                var reads =
                    TableReads.of(
                        jdbcTemplate,
                        () ->
                            assertThat(important(page.getKey(), cookie)).hasSize(page.getValue()));
                assertThat(reads.scans().get("task")).as("%s %s", page, reads).isZero();
                assertThat(reads.rows().get("task"))
                    .as("%s %s", page, reads)
                    .isLessThanOrEqualTo(200);
              }
            });
  }

  @Test
  void 다른_직원의_업무가_많아도_담당자별_중요도_순서는_그_직원의_업무만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    tasks(owner, 20_000);
    jdbcTemplate.update("UPDATE task SET importance = 1 + id % 3 WHERE id % 50 = 1");
    tasks(agent, 3);
    long me = agent.membership().getId();
    List<Long> own =
        jdbcTemplate.queryForList(
            "SELECT id FROM task WHERE assignee_membership_id = ? ORDER BY due_date, due_time"
                + " NULLS LAST, id",
            Long.class,
            me);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              String criteria = "\"status\":\"TODO\",\"assigneeMembershipId\":" + me;
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        assertThat(ids(important(criteria, "null", cookie))).isEqualTo(own);
                      });
              assertThat(reads.scans().get("task")).as("%s", reads).isZero();
              assertThat(reads.rows().get("task")).as("%s", reads).isLessThanOrEqualTo(30);
            });
  }

  @Test
  void 공유_보기의_중요도_순서는_끝난_공유_업무가_많아도_공유된_업무만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    tasks(owner, 20_000);
    jdbcTemplate.update(
        "UPDATE task SET status = 'DONE', completed_at = now() WHERE id IN (SELECT id FROM task"
            + " ORDER BY id LIMIT 200)");
    jdbcTemplate.update("UPDATE task SET importance = 1 WHERE id = (SELECT max(id) FROM task)");
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT t.office_id, 'TASK', t.id, m.id, ?,"
            + " now() FROM task t JOIN office_membership m ON m.office_id = t.office_id WHERE"
            + " (t.status = 'DONE' OR t.id > (SELECT max(id) - 3 FROM task)) AND (m.id = ? OR t.id"
            + " = (SELECT max(id) - 1 FROM task))",
        owner.membership().getId(),
        agent.membership().getId());
    List<Long> own =
        jdbcTemplate.queryForList(
            "SELECT t.id FROM task t WHERE t.status = 'TODO' AND EXISTS (SELECT FROM work_share s"
                + " WHERE s.target_id = t.id) ORDER BY importance, due_date, due_time NULLS LAST,"
                + " id",
            Long.class);
    long twice = jdbcTemplate.queryForObject("SELECT max(id) - 1 FROM task", Long.class);
    assertThat(own).hasSize(3);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              jdbcTemplate.execute("ANALYZE work_share");
              String shared = "\"status\":\"TODO\",\"view\":\"SHARED\"";
              String member = shared + ",\"participantMembershipId\":";
              for (var wanted :
                  Map.of(
                          shared,
                          own,
                          member + agent.membership().getId(),
                          own,
                          member + owner.membership().getId(),
                          List.of(twice),
                          shared + ",\"sourceType\":\"VISIT\"",
                          List.<Long>of())
                      .entrySet()) {
                var reads =
                    TableReads.of(
                        jdbcTemplate,
                        () ->
                            assertThat(ids(important(wanted.getKey(), "null", cookie)))
                                .isEqualTo(wanted.getValue()));
                assertThat(reads.scans().get("task")).as("%s %s", wanted, reads).isZero();
                assertThat(reads.rows().get("task"))
                    .as("%s %s", wanted, reads)
                    .isLessThanOrEqualTo(700);
              }
            });
  }

  private long shareBlocks() {
    return jdbcTemplate.queryForObject(
        "SELECT sum(pg_stat_get_xact_blocks_fetched(c.oid)) FROM pg_class c WHERE c.oid ="
            + " 'work_share'::regclass OR c.oid IN (SELECT indexrelid FROM pg_index WHERE indrelid"
            + " = 'work_share'::regclass)",
        Long.class);
  }

  @Test
  void 고객과_매물_공유가_삼십만_건이어도_공유_보기의_중요도_순서는_업무_공유만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long me = owner.membership().getId();
    tasks(owner, 3);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT ?, kind, n, ?, ?, now() FROM"
            + " generate_series(1, 150000) n, unnest(ARRAY['CUSTOMER', 'PROPERTY']) kind",
        owner.office().getId(),
        agent.membership().getId(),
        me);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT office_id, 'TASK', id, ?, ?, now() FROM"
            + " task",
        agent.membership().getId(),
        me);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              jdbcTemplate.execute("ANALYZE work_share");
              String shared = "\"status\":\"TODO\",\"view\":\"SHARED\"";
              for (String criteria :
                  List.of(
                      shared,
                      shared + ",\"participantMembershipId\":" + agent.membership().getId())) {
                long before = shareBlocks();
                var reads =
                    TableReads.of(
                        jdbcTemplate,
                        () -> assertThat(important(criteria, "null", cookie)).hasSize(3));
                long blocks = shareBlocks() - before;
                assertThat(reads.scans().get("work_share")).as("%s %s", criteria, reads).isZero();
                assertThat(reads.rows().get("work_share"))
                    .as("%s %s", criteria, reads)
                    .isLessThanOrEqualTo(30);
                assertThat(blocks).as(criteria).isLessThanOrEqualTo(100);
              }
            });
  }

  @Test
  void 매물을_지정하면_사무소에_업무가_많아도_그_매물의_업무만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long busy = createProperty(cookie, "업무 매물", categoryIdOf("APARTMENT"));
    long quiet = createProperty(cookie, "빈 매물", categoryIdOf("APARTMENT"));
    tasks(owner, 20_000);
    jdbcTemplate.update(
        "UPDATE task SET related_property_id = ? WHERE id IN (SELECT id FROM task ORDER BY id DESC"
            + " LIMIT 3)",
        busy);
    List<Long> own =
        jdbcTemplate.queryForList(
            "SELECT id FROM task WHERE related_property_id = ? ORDER BY due_date, due_time NULLS"
                + " LAST, id",
            Long.class,
            busy);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute(
                  "CREATE INDEX IF NOT EXISTS ix_task_related_property ON task"
                      + " (related_property_id) WHERE related_property_id IS NOT NULL");
              jdbcTemplate.execute("ANALYZE task");
              for (String sort : List.of("dueDate,asc", "dueDate,desc")) {
                for (long property : List.of(busy, quiet)) {
                  List<Long> expected =
                      property == quiet
                          ? List.of()
                          : sort.equals("dueDate,desc") ? own.reversed() : own;
                  var reads =
                      TableReads.of(
                          jdbcTemplate,
                          () ->
                              assertThat(
                                      ids(
                                          slice(
                                              "\"status\":\"TODO\",\"relatedPropertyId\":"
                                                  + property,
                                              sort,
                                              "null",
                                              cookie)))
                                  .isEqualTo(expected));
                  assertThat(reads.scans().get("task")).as("%s %s", sort, reads).isZero();
                  assertThat(reads.rows().get("task"))
                      .as("%s 세 번 읽는 매물 업무와 계획을 세우며 읽는 몇 건을 더한 수 %s", sort, reads)
                      .isLessThanOrEqualTo(15);
                }
              }
            });
  }

  private static List<Long> ids(JsonNode items) {
    List<Long> found = new ArrayList<>();
    items.forEach(item -> found.add(item.get("taskId").longValue()));
    return found;
  }

  private JsonNode important(String cursor, Cookie cookie) {
    return important("\"status\":\"TODO\"", cursor, cookie);
  }

  private JsonNode important(String criteria, String cursor, Cookie cookie) {
    return slice(criteria, "importance,desc", cursor, cookie);
  }

  private JsonNode slice(String criteria, String sort, String cursor, Cookie cookie) {
    try {
      return AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(
                          URL,
                          "{\"criteria\":{"
                              + criteria
                              + "},\"sort\":\""
                              + sort
                              + "\",\"size\":25,\"cursor\":"
                              + cursor
                              + "}",
                          cookie))
                  .andExpect(status().isOk())
                  .andReturn())
          .get("items");
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void 중요도는_보통이_기본이고_자동_업무도_바꿀_수_있으며_보내지_않으면_그대로다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    String body =
        "{\"title\":\"업무\",\"dueDate\":\"2027-01-05\",\"assigneeMembershipId\":"
            + owner.membership().getId()
            + "%s}";
    mockMvc
        .perform(jsonPostAs("/api/tasks", body.formatted(""), cookie))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.importance").value("NORMAL"));
    mockMvc
        .perform(jsonPostAs("/api/tasks", body.formatted(",\"importance\":\"LOW\""), cookie))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.importance").value("LOW"));
    assertFieldError(
        mockMvc.perform(
            jsonPostAs("/api/tasks", body.formatted(",\"importance\":\"URGENT\""), cookie)),
        "importance",
        "NOT_ALLOWED");
    long automatic =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date, source_type,"
                + " source_id) VALUES (?, '자동', ?, '2027-01-05', 'CONTRACT_BALANCE', 1) RETURNING"
                + " id",
            Long.class,
            owner.office().getId(),
            owner.membership().getId());
    String url = "/api/tasks/" + automatic;
    mockMvc
        .perform(jsonPatchAs(url, "{\"importance\":\"HIGH\"}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.importance").value("HIGH"));
    mockMvc
        .perform(jsonPatchAs(url, "{\"memo\":\"확인\"}", cookie, 2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.importance").value("HIGH"));
    assertFieldError(
        mockMvc.perform(jsonPatchAs(url, "{\"importance\":null}", cookie, 3)),
        "importance",
        "REQUIRED");
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.importance").value("HIGH"));
  }

  @Test
  void 공유_업무_만들기는_중요도를_받지_않고_응답도_그대로다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    String body =
        "{\"title\":\"공유\",\"dueDate\":\"2027-01-05\",\"participantMembershipIds\":["
            + agent.membership().getId()
            + "]%s}";
    mockMvc
        .perform(jsonPostAs("/api/tasks/shared", body.formatted(""), cookieOf(owner)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.task.taskId").isNumber())
        .andExpect(jsonPath("$.task.importance").doesNotExist());
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks/shared", body.formatted(",\"importance\":\"HIGH\""), cookieOf(owner))),
        "importance",
        "NOT_ALLOWED");
  }
}
