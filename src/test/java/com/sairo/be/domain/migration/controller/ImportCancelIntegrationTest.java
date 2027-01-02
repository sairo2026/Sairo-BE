package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportMonthlyPolicy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportCancelIntegrationTest extends ImportIntegrationTestBase {

  @Autowired private Clock clock;

  private long customerBySource(String sourceId) {
    Long id =
        jdbcTemplate.queryForObject(
            "SELECT target_entity_id FROM import_record_link WHERE source_id = ?",
            Long.class,
            sourceId);
    return id == null ? -1 : id;
  }

  private JsonNode cancel(Cookie cookie, long batchId) throws Exception {
    MvcResult result =
        mockMvc
            .perform(jsonPostAs("/api/import-batches/" + batchId + "/cancel", "", cookie))
            .andExpect(status().isOk())
            .andReturn();
    return AuthFlowSupport.json(result);
  }

  @ParameterizedTest
  @ValueSource(strings = {"CUSTOMER", "PROPERTY"})
  void 공동_담당을_더한_자료는_가져오기를_취소해도_지우지_않는다(String type) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    boolean customers = "CUSTOMER".equals(type);
    long batchId =
        customers
            ? readyCustomerBatch(cookie, "S-1,가람,,,", "S-2,나래,,,")
            : readyPropertyBatch(cookie, "S-1,공유매물,,,,,,", "S-2,혼자매물,,,,,,");
    executeBatch(cookie, batchId);
    long shared =
        jdbcTemplate.queryForObject(
            "SELECT target_entity_id FROM import_record_link WHERE source_id = 'S-1'", Long.class);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, ?, ?, ?, ?, now())",
        owner.office().getId(),
        type,
        shared,
        agent.membership().getId(),
        owner.membership().getId());

    JsonNode body = cancel(cookie, batchId);

    assertThat(body.get("cancelledCount").asInt()).isEqualTo(1);
    assertThat(body.get("notCancelled")).hasSize(1);
    assertThat(body.get("notCancelled").get(0).get("entityId").longValue()).isEqualTo(shared);
    assertThat(body.get("notCancelled").get(0).get("reason").asString())
        .isEqualTo("FOLLOW_UP_EDIT");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT id FROM " + (customers ? "customer" : "property"), Long.class))
        .containsExactly(shared);
    assertThat(count("work_share")).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"CUSTOMER", "PROPERTY"})
  void 공유를_해제했거나_담당자를_넘겼거나_등록일을_정정한_자료는_취소해도_지우지_않는다(String type) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long agentId = agent.membership().getId();
    Cookie cookie = cookieOf(owner);
    boolean customers = "CUSTOMER".equals(type);
    String table = customers ? "customer" : "property";
    long batchId =
        customers
            ? readyCustomerBatch(cookie, "S-1,가람,,,", "S-2,나래,,,", "S-3,다온,,,", "S-4,라온,,,")
            : readyPropertyBatch(
                cookie, "S-1,공유매물,,,,,,", "S-2,인계매물,,,,,,", "S-3,정정매물,,,,,,", "S-4,그대로매물,,,,,,");
    executeBatch(cookie, batchId);
    assertThat(count("work_assignment_event")).isZero();
    long unshared = customerBySource("S-1");
    long handed = customerBySource("S-2");
    long corrected = customerBySource("S-3");
    long untouched = customerBySource("S-4");
    String versions = "SELECT version FROM " + table + " WHERE id = ?";
    Long imported = jdbcTemplate.queryForObject(versions, Long.class, unshared);

    String shares = "/api/work/shares/" + type + "/" + unshared;
    String share = "{\"membershipIds\":[%d],\"expectedMembershipIds\":[]}".formatted(agentId);
    String unshare = "{\"membershipIds\":[],\"expectedMembershipIds\":[%d]}".formatted(agentId);
    mockMvc.perform(jsonPutAs(shares, share, cookie, null)).andExpect(status().isOk());
    mockMvc.perform(jsonPutAs(shares, unshare, cookie, null)).andExpect(status().isOk());
    assertThat(count("work_share")).isZero();
    assertThat(jdbcTemplate.queryForObject(versions, Long.class, unshared)).isEqualTo(imported);

    String handover =
        """
        {"toMembershipId":%d,"items":[{"targetType":"%s","targetId":%d,"version":%d}]}
        """
            .formatted(
                agentId, type, handed, jdbcTemplate.queryForObject(versions, Long.class, handed));
    mockMvc.perform(jsonPostAs("/api/work/reassign", handover, cookie)).andExpect(status().isOk());

    Long created =
        jdbcTemplate.queryForObject(
            "SELECT id FROM entity_lifecycle_event WHERE event_type = 'CREATED' AND "
                + table
                + "_id = ?",
            Long.class,
            corrected);
    String correction =
        "{\"effectiveAt\":\"%s\",\"correctionReason\":\"등록일 오입력\"}"
            .formatted(TimeRules.toDisplayOffset(clock.instant().minus(Duration.ofDays(1))));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/entity-lifecycle-events/" + created + "/corrections", correction, cookie))
        .andExpect(status().isCreated());
    assertThat(jdbcTemplate.queryForObject(versions, Long.class, corrected)).isEqualTo(imported);

    JsonNode body = cancel(cookie, batchId);

    assertThat(body.get("cancelledCount").asInt()).isEqualTo(1);
    assertThat(body.get("notCancelled"))
        .hasSize(3)
        .allSatisfy(item -> assertThat(item.get("reason").asString()).isEqualTo("FOLLOW_UP_EDIT"));
    assertThat(jdbcTemplate.queryForList("SELECT id FROM " + table, Long.class))
        .containsExactlyInAnyOrder(unshared, handed, corrected)
        .doesNotContain(untouched);
  }

  private void cancelDuringWrite(Cookie cookie, long batchId, String sql, long id)
      throws Exception {
    try (var worker = Executors.newSingleThreadExecutor();
        var writer =
            java.util.Objects.requireNonNull(jdbcTemplate.getDataSource()).getConnection()) {
      writer.setAutoCommit(false);
      try (var change = writer.prepareStatement(sql)) {
        change.setLong(1, id);
        assertThat(change.executeUpdate()).isEqualTo(1);
      }
      var cancellation = worker.submit(() -> cancel(cookie, batchId));
      boolean blocked = false;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
      try (var probe = writer.createStatement()) {
        while (!cancellation.isDone() && System.nanoTime() < deadline) {
          try (var rs =
              probe.executeQuery(
                  "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted"
                      + " AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))")) {
            if (rs.next() && rs.getBoolean(1)) {
              blocked = true;
              break;
            }
          }
          Thread.sleep(25);
        }
      }
      writer.commit();
      JsonNode body = cancellation.get(30, TimeUnit.SECONDS);
      assertThat(blocked).as("취소 요청이 변경 트랜잭션의 잠금을 기다려야 한다").isTrue();
      assertThat(body.get("cancelledCount").asInt()).isEqualTo(1);
      assertThat(body.get("notCancelled")).hasSize(1);
      assertThat(body.get("notCancelled").get(0).get("entityId").longValue()).isEqualTo(id);
      assertThat(body.get("notCancelled").get(0).get("reason").asString())
          .isEqualTo("FOLLOW_UP_EDIT");
      assertThat(count("import_record_link")).isEqualTo(1);
    }
  }

  @Test
  void 취소가_기다리는_사이_커밋한_고객_수정은_보존한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batchId = readyCustomerBatch(cookie, "C-1,수정대상,,,", "C-2,취소대상,,,");
    executeBatch(cookie, batchId);
    long edited = customerBySource("C-1");
    cancelDuringWrite(
        cookie,
        batchId,
        "UPDATE customer SET memo = '변경', version = version + 1 WHERE id = ?",
        edited);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE id = ?", String.class, edited))
        .isEqualTo("변경");
  }

  @Test
  void 매물_버전_변경_없이_잠금_대기_중_커밋한_사진도_보존한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batchId = readyPropertyBatch(cookie, "P1,사진,서울 1,,,,,", "P2,취소,서울 2,,,,,");
    executeBatch(cookie, batchId);
    long edited = customerBySource("P1");
    cancelDuringWrite(
        cookie,
        batchId,
        "INSERT INTO property_photo (property_id, object_key) VALUES (?, 'synthetic/photo.jpg')",
        edited);
    assertThat(jdbcTemplate.queryForObject("SELECT property_id FROM property_photo", Long.class))
        .isEqualTo(edited);
  }

  private long insertContractWithParty(TestData.Staff owner, Cookie cookie, long customerId)
      throws Exception {
    long property = createProperty(cookie, "계약 매물", categoryIdOf("APARTMENT"));
    Long contract =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id)"
                + " VALUES (?, ?, 'SALE', ?) RETURNING id",
            Long.class,
            owner.office().getId(),
            property,
            owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, customer_id) VALUES"
            + " (?, 'SELLER_LANDLORD', 1, '당사자', ?)",
        contract,
        customerId);
    return contract == null ? -1 : contract;
  }

  @Test
  void 완료_후_24시간_이내에_취소하면_새로_만든_데이터와_연결을_제거한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,김철수,,,");
    executeBatch(cookie, batchId);
    long versionBefore = batchVersion(batchId);

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batchId + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.batchId").value(batchId))
        .andExpect(jsonPath("$.officeId").value(owner.office().getId()))
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.cancelledCount").value(2))
        .andExpect(jsonPath("$.notCancelled.length()").value(0))
        .andExpect(jsonPath("$.rowCount").value(2))
        .andExpect(jsonPath("$.executedAt").exists())
        .andExpect(jsonPath("$.cancellableUntil").doesNotExist())
        .andExpect(jsonPath("$.cancelledAt").exists())
        .andExpect(jsonPath("$.version").value(versionBefore + 1));

    assertThat(count("customer")).isZero();
    assertThat(count("import_record_link")).isZero();
    assertThat(count("entity_lifecycle_event")).isZero();
    assertThat(batchStatus(batchId)).isEqualTo("CANCELLED");
    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("status").asString()).isEqualTo("CANCELLED");
    assertThat(detail.get("cancelledAt").isNull()).isFalse();
    assertThat(detail.get("cancelSummary").get("cancelledCount").asInt()).isEqualTo(2);
    assertThat(detail.get("cancelSummary").get("notCancelled")).isEmpty();
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(2);
  }

  @Test
  void 매물도_취소하면_초안_행과_생성_사건까지_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyPropertyBatch(cookie, "P1,빌딩,서울,101호,30,5,2026.3.5,공실");
    executeBatch(cookie, batchId);

    cancel(cookie, batchId);

    assertThat(count("property")).isZero();
    assertThat(count("entity_lifecycle_event")).isZero();
    assertThat(count("import_record_link")).isZero();
  }

  @Test
  void 후속수정_법정보존_외부연결이_생긴_항목은_제외하고_사유와_함께_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId =
        readyCustomerBatch(cookie, "C-1,상담있음,,,", "C-2,계약있음,,,", "C-3,조율있음,,,", "C-4,그대로,,,");
    executeBatch(cookie, batchId);
    long edited = customerBySource("C-1");
    long contracted = customerBySource("C-2");
    long coordinated = customerBySource("C-3");
    long untouched = customerBySource("C-4");
    createConsultationRow(edited, owner.membership().getId(), "FIRST_INQUIRY");
    insertContractWithParty(owner, cookie, contracted);
    jdbcTemplate.update(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date) VALUES (?, ?, ?, 'COORDINATABLE',"
            + " '2026-12-01', '2026-12-05')",
        owner.office().getId(),
        coordinated,
        owner.membership().getId());

    JsonNode body = cancel(cookie, batchId);

    assertThat(body.get("cancelledCount").asInt()).isEqualTo(1);
    Map<Long, String> reasons = new java.util.HashMap<>();
    body.get("notCancelled")
        .forEach(
            item -> {
              assertThat(item.get("entityType").asString()).isEqualTo("CUSTOMER");
              reasons.put(item.get("entityId").longValue(), item.get("reason").asString());
            });
    assertThat(reasons)
        .containsEntry(edited, "FOLLOW_UP_EDIT")
        .containsEntry(contracted, "LEGAL_RETENTION")
        .containsEntry(coordinated, "EXTERNAL_LINK")
        .hasSize(3);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE id = ?", Long.class, untouched))
        .isZero();
    assertThat(count("customer")).isEqualTo(3);
    assertThat(count("import_record_link")).isEqualTo(3);
    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("cancelSummary").get("cancelledCount").asInt()).isEqualTo(1);
    assertThat(detail.get("cancelSummary").get("notCancelled")).hasSize(3);
  }

  @Test
  void 고객_정보를_수정하면_후속수정으로_보고_취소에서_제외한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,김철수,,,");
    executeBatch(cookie, batchId);
    long customer = customerBySource("C-1");
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/customers/" + customer,
                "{\"memo\":\"수정\"}",
                cookie,
                customerVersion(customer)))
        .andExpect(status().isOk());

    JsonNode body = cancel(cookie, batchId);

    assertThat(body.get("cancelledCount").asInt()).isEqualTo(1);
    assertThat(body.get("notCancelled")).hasSize(1);
    assertThat(body.get("notCancelled").get(0).get("entityId").longValue()).isEqualTo(customer);
    assertThat(body.get("notCancelled").get(0).get("reason").asString())
        .isEqualTo("FOLLOW_UP_EDIT");
  }

  @Test
  void 매물에_계약이_있으면_법정보존_조율_후보면_외부연결_사진이나_수정이_있으면_후속수정으로_제외한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId =
        readyPropertyBatch(
            cookie, "P1,계약,서울 1,,,,,", "P2,조율,서울 2,,,,,", "P3,수정,서울 3,,,,,", "P4,그대로,서울 4,,,,,");
    executeBatch(cookie, batchId);
    long contracted = customerBySource("P1");
    long coordinated = customerBySource("P2");
    long edited = customerBySource("P3");
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id) VALUES"
            + " (?, ?, 'SALE', ?)",
        owner.office().getId(),
        contracted,
        owner.membership().getId());
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
    long coordination =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date) VALUES (?, ?, ?, 'COORDINATABLE',"
                + " '2026-12-01', '2026-12-05') RETURNING id",
            Long.class,
            owner.office().getId(),
            customer,
            owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1)",
        coordination,
        owner.office().getId(),
        coordinated,
        owner.office().getId());
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/properties/" + edited, "{\"memo\":\"수정\"}", cookie, propertyVersion(edited)))
        .andExpect(status().isOk());

    JsonNode body = cancel(cookie, batchId);

    Map<Long, String> reasons = new java.util.HashMap<>();
    body.get("notCancelled")
        .forEach(
            item -> reasons.put(item.get("entityId").longValue(), item.get("reason").asString()));
    assertThat(reasons)
        .containsEntry(contracted, "LEGAL_RETENTION")
        .containsEntry(coordinated, "EXTERNAL_LINK")
        .containsEntry(edited, "FOLLOW_UP_EDIT")
        .hasSize(3);
    assertThat(body.get("cancelledCount").asInt()).isEqualTo(1);
    assertThat(body.get("notCancelled").get(0).get("entityType").asString()).isEqualTo("PROPERTY");
  }

  @Test
  void 같은_사무소의_두_매물_반입을_취소하는_중에도_다른_사무소의_매물_등록과_건수가_유지된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie ownerCookie = cookieOf(owner);
    Cookie otherCookie = cookieOf(other);
    long first = readyPropertyBatch(ownerCookie, "A-1,첫 매물,서울 1,,,,,", "A-2,둘째 매물,서울 2,,,,,");
    long second = readyPropertyBatch(ownerCookie, "B-1,셋째 매물,서울 3,,,,,", "B-2,넷째 매물,서울 4,,,,,");
    executeBatch(ownerCookie, first);
    executeBatch(ownerCookie, second);
    mockMvc
        .perform(authedGet("/api/properties", ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(4));

    long category = categoryIdOf("APARTMENT");
    var begin = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(3)) {
      var cancelFirst =
          workers.submit(
              () -> {
                begin.await();
                return cancel(ownerCookie, first);
              });
      var cancelSecond =
          workers.submit(
              () -> {
                begin.await();
                return cancel(ownerCookie, second);
              });
      var otherOffice =
          workers.submit(
              () -> {
                begin.await();
                return createProperty(otherCookie, "유지한 타 사무소 매물", category);
              });
      begin.countDown();
      assertThat(cancelFirst.get(30, TimeUnit.SECONDS).get("cancelledCount").asInt()).isEqualTo(2);
      assertThat(cancelSecond.get(30, TimeUnit.SECONDS).get("cancelledCount").asInt()).isEqualTo(2);
      assertThat(otherOffice.get(30, TimeUnit.SECONDS)).isPositive();
    }
    mockMvc
        .perform(authedGet("/api/properties", ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(authedGet("/api/properties", otherCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1));
    assertThat(count("property")).isEqualTo(1);
  }

  @Test
  void 취소할_수_있는_신규_데이터가_하나도_없으면_409_IMPORT_NOT_CANCELLABLE이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    executeBatch(cookie, batchId);
    createConsultationRow(customerBySource("C-1"), owner.membership().getId(), "FIRST_INQUIRY");

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + batchId + "/cancel", "", cookie)),
        ErrorCode.IMPORT_NOT_CANCELLABLE);
    assertThat(count("customer")).isEqualTo(1);
    assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
  }

  @Test
  void 같은_파일을_다시_올려_전부_기존_연결이면_취소할_신규_데이터가_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    executeBatch(cookie, readyCustomerBatch(cookie, "C-1,홍길동,,,"));
    long second = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    executeBatch(cookie, second);

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + second + "/cancel", "", cookie)),
        ErrorCode.IMPORT_NOT_CANCELLABLE);
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 취소_기한이_지나면_409_IMPORT_NOT_CANCELLABLE이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    executeBatch(cookie, batchId);
    jdbcTemplate.update(
        "UPDATE import_batch SET executed_at = now() - interval '25 hours', cancellable_until ="
            + " now() - interval '1 hour' WHERE id = ?",
        batchId);

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + batchId + "/cancel", "", cookie)),
        ErrorCode.IMPORT_NOT_CANCELLABLE);
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 완료되지_않았거나_이미_취소한_묶음은_409_IMPORT_NOT_CANCELLABLE이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long uploaded = uploadCustomers(cookie, "C-1,홍길동,,,");
    long done = readyCustomerBatch(cookie, "C-2,김철수,,,");
    executeBatch(cookie, done);
    cancel(cookie, done);

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + uploaded + "/cancel", "", cookie)),
        ErrorCode.IMPORT_NOT_CANCELLABLE);
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + done + "/cancel", "", cookie)),
        ErrorCode.IMPORT_NOT_CANCELLABLE);
  }

  @Test
  void 취소한_묶음이_있어도_월_횟수_제한이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    executeBatch(cookie, batchId);
    cancel(cookie, batchId);

    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.remainingThisMonth").value(ImportMonthlyPolicy.LEGACY_REMAINING))
        .andExpect(jsonPath("$.monthlyLimitUnlimited").value(true))
        .andExpect(jsonPath("$.items[0].status").value("CANCELLED"));
  }

  @Test
  void 취소_If_Match를_보내면_검사하고_권한과_사무소_경계를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    executeBatch(cookie, batchId);
    String url = "/api/import-batches/" + batchId + "/cancel";

    mockMvc
        .perform(jsonPostAs(url, "", cookie).header("If-Match", batchVersion(batchId) + 2))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
    assertError(
        mockMvc.perform(jsonPostAs(url, "", cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs(url, "", cookieOf(agent))), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(jsonPostAs(url, "", null)), ErrorCode.UNAUTHENTICATED);
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 취소_응답의_notCancelled는_제외가_없으면_빈_배열이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    executeBatch(cookie, batchId);

    JsonNode body = cancel(cookie, batchId);

    assertThat(body.get("notCancelled").isArray()).isTrue();
    assertThat(body.get("notCancelled").size()).isZero();
  }

  @Test
  void 가져온_고객의_문의와_연락_시간과_공유는_후속_작업이라_취소하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long batchId = readyCustomerBatch(cookie, "C-1,문의,,,", "C-2,시간,,,", "C-3,공유,,,", "C-4,취소,,,");
    executeBatch(cookie, batchId);
    jdbcTemplate.update(
        "INSERT INTO customer_inquiry (office_id, customer_id, role, status, status_changed_at,"
            + " created_by_membership_id, created_at, updated_at) VALUES (?, ?, 'DEMAND',"
            + " 'INQUIRY', now(), ?, now(), now())",
        office,
        customerBySource("C-1"),
        member);
    jdbcTemplate.update(
        "INSERT INTO customer_contact_hours (customer_id, office_id, windows, updated_at) VALUES"
            + " (?, ?, '[]', now())",
        customerBySource("C-2"),
        office);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'CUSTOMER', ?, ?, ?, now())",
        office,
        customerBySource("C-3"),
        member,
        member);

    JsonNode result = cancel(cookie, batchId);

    assertThat(result.get("cancelledCount").asInt()).isEqualTo(1);
    assertThat(result.get("notCancelled")).hasSize(3);
    result
        .get("notCancelled")
        .forEach(row -> assertThat(row.get("reason").asString()).isEqualTo("FOLLOW_UP_EDIT"));
    assertThat(count("customer_inquiry")).isEqualTo(1);
    assertThat(count("customer_contact_hours")).isEqualTo(1);
    assertThat(count("work_share")).isEqualTo(1);
  }

  @Test
  void 이메일_차단과_발송_기록과_방문_선호와_보관_이력이_있는_고객은_취소해도_지우지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long batchId =
        readyCustomerBatch(cookie, "C-1,차단,,,", "C-2,발송,,,", "C-3,선호,,,", "C-4,보관,,,", "C-5,취소,,,");
    executeBatch(cookie, batchId);
    long suppressed = customerBySource("C-1");
    long mailed = customerBySource("C-2");
    long preferring = customerBySource("C-3");
    long archived = customerBySource("C-4");
    jdbcTemplate.update(
        "INSERT INTO guest_email_suppression (office_id, customer_id, recipient_hash, cause,"
            + " recorded_at) VALUES (?, ?, repeat('a', 64), 6, now())",
        office,
        suppressed);
    jdbcTemplate.update(
        "INSERT INTO guest_email_delivery_feedback (id, office_id, customer_id, link_id,"
            + " recipient_hash, created_at, updated_at) VALUES (gen_random_uuid(), ?, ?, 1,"
            + " repeat('b', 64), now(), now())",
        office,
        mailed);
    jdbcTemplate.update(
        "INSERT INTO customer_visit_preference (office_id, customer_id, preferred_weekdays,"
            + " retention_until, confirmed_at, updated_at) VALUES (?, ?, 'MONDAY',"
            + " current_date + 30, now(), now())",
        office,
        preferring);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'JEONSE')",
        archived);
    mockMvc
        .perform(deleteAs("/api/customers/" + archived, cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(jsonPostAs("/api/customers/" + archived + "/restore", "{}", cookie))
        .andExpect(status().isOk());
    jdbcTemplate.update("DELETE FROM customer_demand_condition WHERE customer_id = ?", archived);

    JsonNode result = cancel(cookie, batchId);

    assertThat(result.get("cancelledCount").asInt()).isEqualTo(1);
    Map<Long, String> reasons = new java.util.HashMap<>();
    result
        .get("notCancelled")
        .forEach(row -> reasons.put(row.get("entityId").longValue(), row.get("reason").asString()));
    assertThat(reasons)
        .containsEntry(suppressed, "EXTERNAL_LINK")
        .containsEntry(mailed, "EXTERNAL_LINK")
        .containsEntry(preferring, "FOLLOW_UP_EDIT")
        .containsEntry(archived, "FOLLOW_UP_EDIT")
        .hasSize(4);
    assertThat(count("guest_email_suppression")).isEqualTo(1);
    assertThat(count("guest_email_delivery_feedback")).isEqualTo(1);
    assertThat(count("customer_visit_preference")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_lifecycle_event WHERE customer_id = ?"
                    + " AND event_type IN ('ARCHIVED', 'RESTORED')",
                Long.class,
                archived))
        .isEqualTo(2);
  }

  @Test
  void 가져온_매물에_문의나_공유를_연결하면_취소하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long batchId =
        readyPropertyBatch(cookie, "P1,문의,서울 1,,,,,", "P2,공유,서울 2,,,,,", "P3,취소,서울 3,,,,,");
    executeBatch(cookie, batchId);
    long customer = createCustomer(cookie, "문의 고객", "010-1111-2222", member);
    jdbcTemplate.update(
        "INSERT INTO customer_inquiry (office_id, customer_id, role, property_id, status,"
            + " status_changed_at, created_by_membership_id, created_at, updated_at) VALUES (?, ?,"
            + " 'OWNER', ?, 'INQUIRY', now(), ?, now(), now())",
        office,
        customer,
        customerBySource("P1"),
        member);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'PROPERTY', ?, ?, ?, now())",
        office,
        customerBySource("P2"),
        member,
        member);

    JsonNode result = cancel(cookie, batchId);

    assertThat(result.get("cancelledCount").asInt()).isEqualTo(1);
    assertThat(result.get("notCancelled")).hasSize(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer_inquiry WHERE property_id IS NOT NULL", Long.class))
        .isEqualTo(1);
  }
}
