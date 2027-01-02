package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.NewJob;
import com.sairo.be.domain.migration.service.BulkJobPurger;
import com.sairo.be.domain.migration.service.BulkJobRunner;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.VersionedId;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.work.assigned-edit-only=true")
class BulkJobIntegrationTest extends ImportIntegrationTestBase {

  private static final String JOBS = "/api/bulk-jobs";

  @Autowired private BulkJobRepository repository;
  @Autowired private BulkJobRunner runner;
  @Autowired private BulkJobPurger purger;
  @Autowired private TransactionTemplate transactions;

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
    JsonNode conflicted = job(cookie, id);
    assertCounts(conflicted, "COMPLETED", 228, 0, 2, 0);
    assertThat(conflicted.get("retryable").booleanValue()).isFalse();
    long rest = create(cookie, batchBody(batch)).get("jobId").longValue();
    assertCounts(job(cookie, rest), "COMPLETED", 2, 0, 0, 0);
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
    assertError(mockMvc.perform(authedGet(JOBS + "/" + id, member)), ErrorCode.FORBIDDEN);
    JsonNode stopped = job(boss, id);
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
    assertThat(managerOf(other)).isNull();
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
    assertThat(job(cookie, id).get("retryable").booleanValue()).isFalse();
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertCounts(job(cookie, id), "COMPLETED", 0, 0, 2, 0);
    assertThat(managerOf(other)).isNull();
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

  private void changeRole(TestData.Staff staff, String role) {
    jdbcTemplate.update(
        "UPDATE office_membership SET role = ? WHERE id = ?", role, staff.membership().getId());
  }

  private List<String> noticesOf(TestData.Staff staff) {
    return jdbcTemplate.queryForList(
        "SELECT message FROM notification WHERE notification_type = 'ASSIGNEE_CHANGED'"
            + " AND message LIKE '%활성화되었습니다.' AND recipient_user_id = ? ORDER BY id",
        String.class, staff.user().getId());
  }

  @Test
  void 충돌한_매물은_다시_시도해도_덮어쓰지_않고_충돌만_남으면_다시_시도할_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long batch = importDrafts(cookie, 2);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 1', managing_membership_id = ?",
        manager.membership().getId());
    List<VersionedId> targets = drafts(owner.office().getId());
    long id = pendingJob(owner, batch, targets);
    long changed = targets.getFirst().id();
    jdbcTemplate.update(
        "UPDATE property SET address = '다른 사람이 고친 주소', version = version + 1 WHERE id = ?",
        changed);
    changeRole(manager, "DEPUTY");
    runner.dispatch(id);
    JsonNode first = job(cookie, id);
    assertCounts(first, "COMPLETED", 0, 0, 2, 0);
    assertThat(first.get("retryable").booleanValue()).isTrue();

    changeRole(manager, "AGENT");
    mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", cookie)).andExpect(status().isOk());

    JsonNode second = job(cookie, id);
    assertCounts(second, "COMPLETED", 1, 0, 1, 0);
    assertThat(second.get("retryable").booleanValue()).isFalse();
    mockMvc
        .perform(authedGet(JOBS + "/" + id + "/items?result=FAILED", cookie))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].targetId").value(changed))
        .andExpect(jsonPath("$.items[0].reason").value("VERSION_CONFLICT"));
    assertThat(drafts(owner.office().getId()))
        .containsExactly(new VersionedId(changed, targets.getFirst().version() + 1));
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 빈_담당자만_채우는_작업은_다시_시도해도_그_사이_정해진_담당자를_덮어쓰지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var creator = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var target = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    long apartment = categoryIdOf("APARTMENT");
    long empty = createProperty(boss, "합성빈담당", apartment);
    long taken = createProperty(boss, "합성정해짐", apartment);
    long edited = createProperty(boss, "합성고쳐짐", apartment);
    long id =
        repository.insert(
            new NewJob(
                owner.office().getId(),
                BulkJobKind.PROPERTY_ASSIGN,
                target.membership().getId(),
                null,
                true,
                null,
                creator.membership().getId(),
                creator.principal().role().name()),
            List.of(
                new VersionedId(empty, propertyVersion(empty)),
                new VersionedId(taken, propertyVersion(taken)),
                new VersionedId(edited, propertyVersion(edited))),
            Instant.now());
    changeRole(target, "DEPUTY");
    runner.dispatch(id);
    assertCounts(job(boss, id), "COMPLETED", 0, 0, 3, 0);
    changeRole(target, "AGENT");
    String assign = "UPDATE property SET managing_membership_id = ?, version = version + ?";
    long chosen = owner.membership().getId();
    jdbcTemplate.update(assign + " WHERE id = ?", chosen, 0, taken);
    jdbcTemplate.update(assign + " WHERE id = ?", chosen, 1, edited);

    mockMvc.perform(jsonPostAs(JOBS + "/" + id + "/retry", "", boss)).andExpect(status().isOk());

    JsonNode retried = job(boss, id);
    assertCounts(retried, "COMPLETED", 1, 1, 1, 0);
    assertThat(retried.get("onlyUnassigned").booleanValue()).isTrue();
    assertThat(job(cookieOf(creator), id).get("onlyUnassigned").booleanValue()).isTrue();
    assertError(
        mockMvc.perform(authedGet(JOBS + "/" + id, cookieOf(target))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(managerOf(empty)).isEqualTo(target.membership().getId());
    assertThat(managerOf(taken)).isEqualTo(chosen);
    assertThat(managerOf(edited)).isEqualTo(chosen);

    String select =
        ",\"selection\":{\"type\":\"ITEMS\",\"items\":["
            + item(edited, propertyVersion(edited))
            + "]}}";
    String body =
        "{\"kind\":\"PROPERTY_ASSIGN\",\"managingMembershipId\":" + target.membership().getId();
    JsonNode kept = create(boss, body + ",\"onlyUnassigned\":true" + select);
    assertThat(kept.get("onlyUnassigned").booleanValue()).isTrue();
    assertThat(managerOf(edited)).isEqualTo(chosen);
    assertThat(create(boss, body + select).get("onlyUnassigned").booleanValue()).isFalse();
    assertThat(managerOf(edited)).isEqualTo(target.membership().getId());
    JsonNode activation =
        job(boss, pendingJob(owner, null, List.of(new VersionedId(empty, propertyVersion(empty)))));
    assertThat(activation.get("onlyUnassigned").booleanValue()).isFalse();
  }

  @Test
  void 권한이_바뀐_직원은_이전_작업의_이름과_목록을_볼_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long property = createProperty(member, "합성담당매물", categoryIdOf("APARTMENT"));
    long assign =
        create(
                member,
                "{\"kind\":\"PROPERTY_ASSIGN\",\"managingMembershipId\":"
                    + owner.membership().getId()
                    + ",\"selection\":{\"type\":\"ITEMS\",\"items\":["
                    + item(property, propertyVersion(property))
                    + "]}}")
            .get("jobId")
            .longValue();
    long activate = create(member, batchBody(importDrafts(member, 1))).get("jobId").longValue();
    mockMvc.perform(authedGet(JOBS, member)).andExpect(jsonPath("$.items.length()").value(2));

    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + agent.membership().getId(),
                "{\"allowed\":false}",
                boss,
                null))
        .andExpect(status().isOk());
    for (String path : List.of("/" + activate, "/" + activate + "/items")) {
      assertError(mockMvc.perform(authedGet(JOBS + path, member)), ErrorCode.FORBIDDEN);
    }
    mockMvc
        .perform(authedGet(JOBS + "/" + assign + "/items", member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].name").value("합성담당매물"));
    mockMvc
        .perform(authedGet(JOBS, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].jobId").value(assign));

    changeRole(agent, "DEPUTY");
    var before = agent.principal();
    Cookie demoted =
        sessions.cookie(
            sessions.createMemberSession(
                new StaffPrincipal(
                    before.userId(),
                    before.membershipId(),
                    before.officeId(),
                    before.name(),
                    StaffRole.DEPUTY),
                Instant.now(),
                Instant.now()));
    for (Cookie cookie : List.of(member, demoted)) {
      for (long id : List.of(assign, activate)) {
        assertError(mockMvc.perform(authedGet(JOBS + "/" + id, cookie)), ErrorCode.FORBIDDEN);
        assertError(
            mockMvc.perform(authedGet(JOBS + "/" + id + "/items", cookie)), ErrorCode.FORBIDDEN);
      }
    }
    assertError(mockMvc.perform(authedGet(JOBS, member)), ErrorCode.FORBIDDEN);
    mockMvc
        .perform(authedGet(JOBS, demoted))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
    mockMvc.perform(authedGet(JOBS, boss)).andExpect(jsonPath("$.items.length()").value(2));
  }

  @Test
  void 담당_알림은_실제로_담당이_바뀐_매물만_받는_사람별로_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie boss = cookieOf(owner);
    long batch = importDrafts(boss, 3);
    jdbcTemplate.update("UPDATE property SET address = '시험로 1', managing_membership_id = NULL");
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE name = '합성초안1'",
        agent.membership().getId());
    long id =
        create(
                boss,
                "{\"kind\":\"PROPERTY_ACTIVATE\",\"managingMembershipId\":"
                    + agent.membership().getId()
                    + ",\"selection\":{\"type\":\"IMPORT_BATCH\",\"batchId\":"
                    + batch
                    + "}}")
            .get("jobId")
            .longValue();
    assertCounts(job(boss, id), "COMPLETED", 3, 0, 0, 0);
    assertThat(noticesOf(agent)).singleElement().asString().contains("매물 2건");

    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + deputy.membership().getId(),
                "{\"allowed\":true}",
                boss,
                null))
        .andExpect(status().isOk());
    Cookie helper = cookieOf(deputy);
    long mine = importDraftsNamed(helper, "D", 2);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 2', managing_membership_id = NULL"
            + " WHERE registration_stage = 'DRAFT'");
    assertCounts(
        job(helper, create(helper, batchBody(mine)).get("jobId").longValue()),
        "COMPLETED",
        2,
        0,
        0,
        0);
    assertThat(noticesOf(owner)).singleElement().asString().contains("매물 2건");
    assertThat(noticesOf(agent)).hasSize(1);
  }

  private long importDraftsNamed(Cookie cookie, String prefix, int count) throws Exception {
    long batch =
        readyPropertyBatch(
            cookie,
            IntStream.rangeClosed(1, count)
                .mapToObj(i -> prefix + "-" + i + ",추가초안" + i + ",,,,,,")
                .toArray(String[]::new));
    executeBatch(cookie, batch);
    return batch;
  }

  @Test
  void 미리보기의_사유는_실제_실행_결과와_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    importDrafts(cookie, 6);
    jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id WHERE name <> '합성초안2'");
    jdbcTemplate.update(
        "WITH added AS (INSERT INTO property_category (office_id, code, name, is_system, active)"
            + " VALUES (NULL, 'UNCLASSIFIED', '미분류', true, false) RETURNING id) UPDATE property"
            + " SET category_id = added.id FROM added WHERE name = '합성초안6'");
    List<VersionedId> drafts = drafts(owner.office().getId());
    archive(drafts.get(2).id());
    jdbcTemplate.update(
        "UPDATE property SET registration_stage = 'ACTIVE' WHERE id = ?", drafts.get(3).id());
    String body =
        "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"ITEMS\",\"items\":["
            + item(drafts.get(0).id(), drafts.get(0).version())
            + ","
            + item(drafts.get(1).id(), drafts.get(1).version())
            + ","
            + item(drafts.get(2).id(), propertyVersion(drafts.get(2).id()))
            + ","
            + item(drafts.get(3).id(), propertyVersion(drafts.get(3).id()))
            + ","
            + item(drafts.get(4).id(), drafts.get(4).version() + 7)
            + ","
            + item(drafts.get(5).id(), drafts.get(5).version())
            + ","
            + item(987_654_321L, 1)
            + "]}}";
    JsonNode preview =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(JOBS + "/preview", body, cookie))
                .andExpect(status().isOk())
                .andReturn());
    Map<String, Long> expected = new TreeMap<>();
    preview
        .get("breakdown")
        .forEach(row -> expected.put(row.get("reason").asString(), row.get("count").longValue()));
    long id = create(cookie, body).get("jobId").longValue();
    Map<String, Long> actual = new TreeMap<>();
    AuthFlowSupport.json(mockMvc.perform(authedGet(JOBS + "/" + id + "/items", cookie)).andReturn())
        .get("items")
        .forEach(
            row ->
                actual.merge(
                    row.get("reason").isNull() ? "READY" : row.get("reason").asString(),
                    1L,
                    Long::sum));
    assertThat(actual)
        .containsOnlyKeys(
            "READY",
            "ADDRESS_REQUIRED",
            "CATEGORY_REQUIRED",
            "PROPERTY_ARCHIVED",
            "ALREADY_ACTIVE",
            "VERSION_CONFLICT",
            "RESOURCE_NOT_FOUND");
    assertThat(expected).isEqualTo(actual);
  }

  @ParameterizedTest
  @ValueSource(strings = {"IMPORT_BATCH", "ITEMS", "FILTER"})
  void 가져온_매물은_어떤_선택으로_일괄_활성화해도_되돌릴_수_있다(String selection) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = importDrafts(cookie, 2);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 ' || id, managing_membership_id = NULL");
    assertCounts(
        job(
            cookie,
            create(cookie, activateBody(selection, batch, owner.office().getId()))
                .get("jobId")
                .longValue()),
        "COMPLETED",
        2,
        0,
        0,
        0);
    List<Long> ids = jdbcTemplate.queryForList("SELECT id FROM property ORDER BY id", Long.class);

    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-batches/" + batch + "/property-activation/undo",
                "{\"confirm\":true,\"items\":[" + undo(ids.get(0)) + "," + undo(ids.get(1)) + "]}",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("RESTORED"))
        .andExpect(jsonPath("$.items[1].status").value("RESTORED"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE registration_stage = 'DRAFT'"
                    + " AND managing_membership_id IS NULL AND address = '시험로 ' || id",
                Long.class))
        .isEqualTo(2);
  }

  private String activateBody(String selection, long batch, long office) {
    String detail =
        switch (selection) {
          case "IMPORT_BATCH" -> "\"batchId\":" + batch;
          case "FILTER" -> "\"property\":{\"registrationStage\":\"DRAFT\"}";
          default ->
              "\"items\":["
                  + drafts(office).stream()
                      .map(draft -> item(draft.id(), draft.version()))
                      .collect(Collectors.joining(","))
                  + "]";
        };
    return "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\""
        + selection
        + "\","
        + detail
        + "}}";
  }

  private String undo(long property) {
    return "{\"propertyId\":" + property + ",\"version\":" + propertyVersion(property) + "}";
  }

  @Test
  void 일괄_활성화도_다른_직원이_담당하는_매물은_바꾸지_않고_미리보기도_같게_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var uploader = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(uploader);
    long batch = importDrafts(member, 2);
    jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE name = '합성초안1'",
        manager.membership().getId());

    mockMvc
        .perform(jsonPostAs(JOBS + "/preview", batchBody(batch), member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.breakdown[0].reason").value("MANAGER_UNAVAILABLE"))
        .andExpect(jsonPath("$.breakdown[0].count").value(1))
        .andExpect(jsonPath("$.breakdown[1].reason").value("READY"))
        .andExpect(jsonPath("$.breakdown[1].count").value(1));
    long id = create(member, batchBody(batch)).get("jobId").longValue();

    assertCounts(job(member, id), "COMPLETED", 1, 0, 1, 0);
    mockMvc
        .perform(authedGet(JOBS + "/" + id + "/items?result=FAILED", member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].name").value("합성초안1"))
        .andExpect(jsonPath("$.items[0].reason").value("MANAGER_UNAVAILABLE"));
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT name FROM property WHERE registration_stage = 'DRAFT'", String.class))
        .containsExactly("합성초안1");
  }

  @Test
  void 중개보조원의_일괄_활성화도_본인이_올렸고_담당자가_없는_초안만_바꾼다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie deputy = importingDeputy(owner);
    Cookie colleague = importingDeputy(owner);
    long mine = importDraftsNamed(deputy, "M", 2);
    long ranByOwner = readyPropertyBatch(deputy, "S-1,대표가저장,,,,,,");
    executeBatch(cookieOf(owner), ranByOwner);
    long others = importDraftsNamed(colleague, "O", 1);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 ' || id, managing_membership_id = NULL");
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = (SELECT min(target_entity_id)"
            + " FROM import_record_link WHERE batch_id = ?)",
        agent.membership().getId(),
        mine);

    for (long[] expected : new long[][] {{mine, 1, 1}, {ranByOwner, 0, 1}}) {
      JsonNode breakdown =
          AuthFlowSupport.json(
                  mockMvc
                      .perform(jsonPostAs(JOBS + "/preview", batchBody(expected[0]), deputy))
                      .andExpect(status().isOk())
                      .andReturn())
              .get("breakdown");
      assertThat(breakdown.get(0).get("reason").asString()).isEqualTo("MANAGER_UNAVAILABLE");
      assertThat(breakdown.get(0).get("count").longValue()).isEqualTo(expected[2]);
      long id = create(deputy, batchBody(expected[0])).get("jobId").longValue();
      JsonNode done = job(deputy, id);
      assertThat(done.get("succeeded").longValue()).isEqualTo(expected[1]);
      assertThat(done.get("failed").longValue()).isEqualTo(expected[2]);
    }
    assertError(
        mockMvc.perform(jsonPostAs(JOBS, batchBody(others), deputy)), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE registration_stage = 'ACTIVE'", Long.class))
        .isEqualTo(1);
  }

  private Cookie importingDeputy(TestData.Staff owner) throws Exception {
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + deputy.membership().getId(),
                "{\"allowed\":true}",
                cookieOf(owner),
                null))
        .andExpect(status().isOk());
    return cookieOf(deputy);
  }

  @Test
  void 정리하는_동안_다시_연_작업은_지우지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = create(cookie, batchBody(importDrafts(cookie, 1))).get("jobId").longValue();
    jdbcTemplate.update(
        "UPDATE bulk_job SET finished_at = now() - interval '100 days' WHERE id = ?", id);
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<Integer> removed =
          transactions.execute(
              tx -> {
                jdbcTemplate.update(
                    "UPDATE bulk_job SET status = 'PENDING', finished_at = NULL WHERE id = ?", id);
                Future<Integer> purge = pool.submit(() -> purger.purge(Instant.now()));
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> purge.isDone() || waitingForLock("DELETE FROM bulk_job%"));
                return purge;
              });
      assertThat(removed.get(20, TimeUnit.SECONDS)).isZero();
    }
    assertThat(count("bulk_job")).isEqualTo(1);
    assertThat(count("bulk_job_item")).isEqualTo(1);
  }

  @Test
  void 보관_기간이_지난_작업은_다시_열_수_없고_나누어_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    List<VersionedId> many =
        LongStream.rangeClosed(1, 4_500).mapToObj(id -> new VersionedId(id, 1)).toList();
    long old = pendingJob(owner, null, many);
    long kept = pendingJob(owner, null, many.subList(0, 2));
    jdbcTemplate.update(
        "UPDATE bulk_job SET status = 'FAILED', finished_at = now() - interval '91 days'"
            + " WHERE id = ?",
        old);
    jdbcTemplate.update(
        "UPDATE bulk_job SET status = 'FAILED', finished_at = now() - interval '89 days'"
            + " WHERE id = ?",
        kept);
    assertError(mockMvc.perform(authedGet(JOBS + "/" + old, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs(JOBS + "/" + old + "/retry", "", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(authedGet(JOBS, cookie))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].jobId").value(kept));

    assertThat(purger.purge(Instant.now())).isEqualTo(1);

    assertThat(count("bulk_job")).isEqualTo(1);
    assertThat(count("bulk_job_item")).isEqualTo(2);
  }

  private boolean waitingForLock(String query) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT EXISTS (SELECT FROM pg_stat_activity WHERE wait_event_type = 'Lock'"
                + " AND query LIKE ?)",
            Boolean.class,
            query));
  }

  private static String item(long id, long version) {
    return "{\"id\":" + id + ",\"version\":" + version + "}";
  }

  private Long managerOf(long property) {
    return jdbcTemplate.queryForObject(
        "SELECT managing_membership_id FROM property WHERE id = ?", Long.class, property);
  }
}
