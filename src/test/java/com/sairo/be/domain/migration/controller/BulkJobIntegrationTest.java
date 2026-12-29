package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.NewJob;
import com.sairo.be.domain.migration.service.BulkJobRunner;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.VersionedId;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class BulkJobIntegrationTest extends ImportIntegrationTestBase {

  private static final String JOBS = "/api/bulk-jobs";

  @Autowired private BulkJobRepository repository;
  @Autowired private BulkJobRunner runner;

  private JsonNode create(Cookie cookie, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs(JOBS, body, cookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private JsonNode job(Cookie cookie, long id) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(JOBS + "/" + id, cookie)).andExpect(status().isOk()).andReturn());
  }

  private static void assertCounts(
      JsonNode job, String status, int succeeded, int unchanged, int failed, int unprocessed) {
    assertThat(job.get("status").asString()).isEqualTo(status);
    assertThat(job.get("succeeded").intValue()).isEqualTo(succeeded);
    assertThat(job.get("unchanged").intValue()).isEqualTo(unchanged);
    assertThat(job.get("failed").intValue()).isEqualTo(failed);
    assertThat(job.get("unprocessed").intValue()).isEqualTo(unprocessed);
    assertThat(job.get("total").intValue()).isEqualTo(succeeded + unchanged + failed + unprocessed);
  }

  private long importDrafts(Cookie cookie, int count) throws Exception {
    long batch =
        readyPropertyBatch(
            cookie,
            IntStream.rangeClosed(1, count)
                .mapToObj(i -> "P-" + i + ",합성초안" + i + ",,,,,,")
                .toArray(String[]::new));
    executeBatch(cookie, batch);
    return batch;
  }

  private static String batchBody(long batch) {
    return "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"IMPORT_BATCH\",\"batchId\":"
        + batch
        + "}}";
  }

  private long pendingJob(TestData.Staff staff, Long batch, List<VersionedId> targets) {
    return repository.insert(
        new NewJob(
            staff.office().getId(),
            BulkJobKind.PROPERTY_ACTIVATE,
            null,
            null,
            false,
            batch,
            staff.membership().getId(),
            staff.principal().role().name()),
        targets,
        Instant.now());
  }

  private List<VersionedId> drafts(long officeId) {
    return jdbcTemplate.query(
        "SELECT id, version FROM property WHERE office_id = ? AND registration_stage = 'DRAFT'"
            + " ORDER BY id",
        (rs, n) -> new VersionedId(rs.getLong(1), rs.getLong(2)),
        officeId);
  }

  @Test
  void 가져온_묶음_전체를_활성화하고_실패한_매물만_다시_처리한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = importDrafts(cookie, 230);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 ' || id, managing_membership_id = NULL"
            + " WHERE office_id = ? AND name NOT IN ('합성초안3', '합성초안204')",
        owner.office().getId());
    mockMvc
        .perform(jsonPostAs(JOBS + "/preview", batchBody(batch), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(230))
        .andExpect(jsonPath("$.breakdown[0].reason").value("ADDRESS_REQUIRED"))
        .andExpect(jsonPath("$.breakdown[0].count").value(2))
        .andExpect(jsonPath("$.breakdown[1].reason").value("READY"))
        .andExpect(jsonPath("$.breakdown[1].count").value(228));
    assertThat(count("bulk_job")).isZero();

    long id = create(cookie, batchBody(batch)).get("jobId").longValue();
    JsonNode done = job(cookie, id);
    assertCounts(done, "COMPLETED", 228, 0, 2, 0);
    assertThat(done.get("retryable").booleanValue()).isTrue();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id = ? AND registration_stage ="
                    + " 'ACTIVE' AND managing_membership_id = ? AND version = 2",
                Long.class,
                owner.office().getId(),
                owner.membership().getId()))
        .isEqualTo(228);
    mockMvc
        .perform(authedGet(JOBS + "/" + id + "/items?result=FAILED", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].name").value("합성초안3"))
        .andExpect(jsonPath("$.items[0].reason").value("ADDRESS_REQUIRED"));
    mockMvc
        .perform(authedGet(JOBS + "/" + id + "/items?size=100&cursor=200", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(30))
        .andExpect(jsonPath("$.items[0].itemNo").value(201))
        .andExpect(jsonPath("$.nextCursor").doesNotExist());

    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 0', version = version + 1"
            + " WHERE office_id = ? AND registration_stage = 'DRAFT'",
        owner.office().getId());
    mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", cookie)).andExpect(status().isOk());
    assertCounts(job(cookie, id), "COMPLETED", 230, 0, 0, 0);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id = ? AND version = 2",
                Long.class,
                owner.office().getId()))
        .isEqualTo(228);
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 같은_멱등_키는_작업을_하나만_만들고_다른_사무소는_볼_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = importDrafts(cookie, 1);
    long first = 0;
    for (int i = 0; i < 2; i++) {
      long id =
          AuthFlowSupport.json(
                  mockMvc
                      .perform(
                          jsonPostAs(JOBS, batchBody(batch), cookie)
                              .header("Idempotency-Key", "bulk-1"))
                      .andExpect(status().isCreated())
                      .andReturn())
              .get("jobId")
              .longValue();
      assertThat(first == 0 || first == id).isTrue();
      first = id;
    }
    assertThat(count("bulk_job")).isEqualTo(1);
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    for (Cookie other : List.of(foreign, agent)) {
      assertError(
          mockMvc.perform(authedGet(JOBS + "/" + first, other)), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(authedGet(JOBS + "/" + first + "/items", other)),
          ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(jsonPostAs(JOBS + "/" + first + "/cancel", "", other)),
          ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(jsonPostAs(JOBS + "/" + first + "/retry", "", other)),
          ErrorCode.RESOURCE_NOT_FOUND);
      mockMvc
          .perform(authedGet(JOBS, other))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items.length()").value(0));
      assertError(
          mockMvc.perform(jsonPostAs(JOBS, batchBody(batch), other)), ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  @Test
  void 직원은_자기_묶음을_처리하고_권한이_회수되면_멈췄다가_이어서_처리한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long batch = importDrafts(member, 2);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 1', managing_membership_id = NULL"
            + " WHERE office_id = ?",
        owner.office().getId());
    long id = pendingJob(agent, batch, drafts(owner.office().getId()));
    String permission = "/api/import-permissions/" + agent.membership().getId();
    mockMvc
        .perform(jsonPutAs(permission, "{\"allowed\":false}", boss, null))
        .andExpect(status().isOk());
    runner.dispatch(id);
    JsonNode stopped = job(member, id);
    assertCounts(stopped, "FAILED", 0, 0, 0, 2);
    assertThat(stopped.get("failureReason").asString()).isEqualTo("PERMISSION_REVOKED");
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", member)), ErrorCode.FORBIDDEN);
    assertThat(drafts(owner.office().getId())).hasSize(2);

    mockMvc
        .perform(jsonPutAs(permission, "{\"allowed\":true}", boss, null))
        .andExpect(status().isOk());
    mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", member)).andExpect(status().isOk());
    assertCounts(job(member, id), "COMPLETED", 2, 0, 0, 0);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT managing_membership_id FROM property WHERE office_id = ?",
                Long.class,
                owner.office().getId()))
        .containsExactly(agent.membership().getId());
  }

  @Test
  void 취소한_작업은_더_처리하지_않고_동시_작업은_두_개까지_받는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = importDrafts(cookie, 1);
    jdbcTemplate.update("UPDATE property SET address = '시험로 1'");
    List<VersionedId> targets = drafts(owner.office().getId());
    long first = pendingJob(owner, batch, targets);
    pendingJob(owner, batch, targets);
    assertError(
        mockMvc.perform(jsonPostAs(JOBS, batchBody(batch), cookie)), ErrorCode.RATE_LIMITED);
    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(jsonPostAs(JOBS + "/" + first + "/cancel", "", cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.status").value("CANCELLED"))
          .andExpect(jsonPath("$.cancellable").value(false));
    }
    runner.dispatch(first);
    assertCounts(job(cookie, first), "CANCELLED", 0, 0, 0, 1);
    assertThat(drafts(owner.office().getId())).hasSize(1);
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/" + first + "/retry", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    long done = create(cookie, batchBody(batch)).get("jobId").longValue();
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/" + done + "/cancel", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 멈춘_작업은_시간이_지나야_이어받고_이미_처리한_항목을_반복하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = importDrafts(cookie, 3);
    jdbcTemplate.update("UPDATE property SET address = '시험로 1'");
    long id = pendingJob(owner, batch, drafts(owner.office().getId()));
    Instant now = Instant.now();
    assertThat(repository.claim(id, now, now.minusSeconds(120))).contains(1);
    jdbcTemplate.update(
        "UPDATE bulk_job_item SET result = 'FAILED', reason = 'TEMPORARY_ERROR'"
            + " WHERE job_id = ? AND item_no = 1",
        id);
    jdbcTemplate.update("UPDATE bulk_job SET failed_count = 1 WHERE id = ?", id);
    runner.dispatch(id);
    assertCounts(job(cookie, id), "RUNNING", 0, 0, 1, 2);
    jdbcTemplate.update(
        "UPDATE bulk_job SET updated_at = now() - interval '10 minutes' WHERE id = ?", id);
    assertThat(repository.findResumable(now, now.minusSeconds(120), 20)).contains(id);
    runner.dispatch(id);
    assertCounts(job(cookie, id), "COMPLETED", 2, 0, 1, 0);
  }

  @Test
  void 조건으로_고른_매물의_담당자를_바꾸고_충돌과_없는_매물은_사유를_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long apartment = categoryIdOf("APARTMENT");
    long one = createProperty(cookie, "합성담당하나", apartment);
    long two = createProperty(cookie, "합성담당둘", apartment);
    long other = createProperty(cookie, "별도매물", apartment);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?",
        agent.membership().getId(),
        two);
    long target = agent.membership().getId();
    long id =
        create(
                cookie,
                "{\"kind\":\"PROPERTY_ASSIGN\",\"managingMembershipId\":"
                    + target
                    + ",\"selection\":{\"type\":\"FILTER\",\"property\":{\"keyword\":\"합성담당\"}}}")
            .get("jobId")
            .longValue();
    assertCounts(job(cookie, id), "COMPLETED", 1, 1, 0, 0);
    assertThat(managerOf(one)).isEqualTo(target);
    assertThat(managerOf(other)).isNotEqualTo(target);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE notification_type = 'ASSIGNEE_CHANGED'",
                Long.class))
        .isEqualTo(1);

    long foreign =
        createProperty(cookieOf(newStaff(OfficeMembershipRole.OWNER)), "다른사무소", apartment);
    id =
        create(
                cookie,
                "{\"kind\":\"PROPERTY_ASSIGN\",\"managingMembershipId\":"
                    + target
                    + ",\"selection\":{\"type\":\"ITEMS\",\"items\":[{\"id\":"
                    + other
                    + ",\"version\":"
                    + (propertyVersion(other) + 5)
                    + "},{\"id\":"
                    + foreign
                    + ",\"version\":1}]}}")
            .get("jobId")
            .longValue();
    assertCounts(job(cookie, id), "COMPLETED", 0, 0, 2, 0);
    mockMvc
        .perform(authedGet(JOBS + "/" + id + "/items", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].reason").value("VERSION_CONFLICT"))
        .andExpect(jsonPath("$.items[1].reason").value("RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.items[1].name").doesNotExist());
    mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", cookie)).andExpect(status().isOk());
    assertCounts(job(cookie, id), "COMPLETED", 1, 0, 1, 0);
  }

  @Test
  void 매물_카테고리와_고객_담당자도_항목별로_바꾼다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long apartment = categoryIdOf("APARTMENT");
    long officetel = categoryIdOf("OFFICETEL");
    long one = createProperty(cookie, "분류하나", apartment);
    long two = createProperty(cookie, "분류둘", officetel);
    long archived = createProperty(cookie, "분류보관", apartment);
    archive(archived);
    long id =
        create(
                cookie,
                "{\"kind\":\"PROPERTY_CATEGORY\",\"categoryId\":"
                    + officetel
                    + ",\"selection\":{\"type\":\"ITEMS\",\"items\":["
                    + item(one, propertyVersion(one))
                    + ","
                    + item(two, propertyVersion(two))
                    + ","
                    + item(archived, propertyVersion(archived))
                    + "]}}")
            .get("jobId")
            .longValue();
    assertCounts(job(cookie, id), "COMPLETED", 1, 1, 1, 0);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT category_id FROM property WHERE id = ?", Long.class, one))
        .isEqualTo(officetel);

    long officeId = owner.office().getId();
    long customer = insertCustomer(officeId, owner.membership().getId(), "합성고객하나");
    insertCustomer(officeId, owner.membership().getId(), "합성고객둘");
    insertCustomer(officeId, owner.membership().getId(), "무관");
    id =
        create(
                cookie,
                "{\"kind\":\"CUSTOMER_ASSIGN\",\"managingMembershipId\":"
                    + agent.membership().getId()
                    + ",\"selection\":{\"type\":\"FILTER\",\"customer\":{\"keyword\":\"합성고객\"}}}")
            .get("jobId")
            .longValue();
    assertCounts(job(cookie, id), "COMPLETED", 2, 0, 0, 0);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT managing_membership_id FROM customer WHERE id = ?", Long.class, customer))
        .isEqualTo(agent.membership().getId());
  }

  @Test
  void 중개보조원과_잘못된_요청은_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie cookie = cookieOf(owner);
    String filter =
        "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"FILTER\",\"property\":{}}}";
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/preview", filter, cookieOf(deputy))),
        ErrorCode.FORBIDDEN);
    mockMvc
        .perform(jsonPostAs(JOBS + "/preview", filter, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(0));
    for (String body :
        List.of(
            filter,
            "{}",
            "{\"kind\":\"PROPERTY_ASSIGN\",\"selection\":{\"type\":\"FILTER\",\"property\":{}}}",
            "{\"kind\":\"PROPERTY_CATEGORY\",\"selection\":{\"type\":\"FILTER\",\"property\":{}}}",
            "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"ITEMS\",\"items\":[]}}",
            "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"FILTER\",\"property\":"
                + "{\"archived\":true}}}")) {
      assertError(mockMvc.perform(jsonPostAs(JOBS, body, cookie)), ErrorCode.INVALID_REQUEST);
    }
    assertThat(count("bulk_job")).isZero();
  }

  private static String item(long id, long version) {
    return "{\"id\":" + id + ",\"version\":" + version + "}";
  }

  private Long managerOf(long property) {
    return jdbcTemplate.queryForObject(
        "SELECT managing_membership_id FROM property WHERE id = ?", Long.class, property);
  }
}
