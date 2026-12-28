package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.service.ImportQuotaService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportExecuteIntegrationTest extends ImportIntegrationTestBase {

  @org.springframework.beans.factory.annotation.Autowired
  private com.sairo.be.domain.migration.service.ImportRunTransactions importRunTransactions;

  @org.springframework.beans.factory.annotation.Autowired private ImportBatchJdbcRepository batches;

  @Test
  void 실행하면_EXECUTING으로_응답하고_끝난_뒤_COMPLETED가_된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,01012345678,a@b.co,메모", "C-2,김철수,,,");
    long versionBefore = batchVersion(batchId);

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batchId + "/execute", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.batchId").value(batchId))
        .andExpect(jsonPath("$.status").value("EXECUTING"))
        .andExpect(jsonPath("$.cancellableUntil").doesNotExist())
        .andExpect(jsonPath("$.officeId").value(owner.office().getId()))
        .andExpect(jsonPath("$.version").value(versionBefore + 1))
        .andExpect(jsonPath("$.createdAt").exists())
        .andExpect(jsonPath("$.updatedAt").exists());

    assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(detail.get("counts").get("total").asInt()).isEqualTo(2);
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(2);
    assertThat(detail.get("counts").get("failed").asInt()).isZero();
    assertThat(detail.get("counts").get("unprocessed").asInt()).isZero();
    assertThat(detail.get("executedAt").isNull()).isFalse();
    assertThat(detail.get("cancellableUntil").isNull()).isFalse();
    assertThat(detail.get("failureReason").isNull()).isTrue();
    assertThat(count("customer")).isEqualTo(2);
    assertThat(count("import_record_link")).isEqualTo(2);
    assertThat(count("import_row_result")).isEqualTo(2);
  }

  @Test
  void 오래_멈춘_EXECUTING_배치만_실패로_돌려_다시_시도할_수_있게_한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long stuck = readyCustomerBatch(cookie, "C-1,홍길동,01012345678,a@b.co,메모", "C-2,김철수,,,");
    long fresh = readyCustomerBatch(cookie, "C-3,박영희,01099998888,c@d.co,메모");
    long progressing = readyCustomerBatch(cookie, "C-4,최민수,01077776666,e@f.co,메모");
    jdbcTemplate.update(
        "UPDATE import_batch SET status = 'EXECUTING', updated_at = now() - interval '2 hours'"
            + " WHERE id IN (?, ?)",
        stuck,
        progressing);
    jdbcTemplate.update(
        "INSERT INTO import_row_result (batch_id, office_id, source_row_number, result)"
            + " SELECT id, office_id, 1, 'SUCCEEDED' FROM import_batch WHERE id = ?",
        progressing);
    jdbcTemplate.update("UPDATE import_batch SET status = 'EXECUTING' WHERE id = ?", fresh);

    java.time.Instant oldGeneration =
        jdbcTemplate
            .queryForObject(
                "SELECT updated_at FROM import_batch WHERE id = ?", java.sql.Timestamp.class, stuck)
            .toInstant();

    int recovered =
        new com.sairo.be.domain.migration.service.ImportStuckBatchRecovery(
                org.springframework.jdbc.core.simple.JdbcClient.create(jdbcTemplate),
                importRunTransactions)
            .recover();

    assertThat(recovered).isEqualTo(1);
    assertThat(batchStatus(stuck)).isEqualTo("FAILED");
    assertThat(batchStatus(fresh)).isEqualTo("EXECUTING");
    assertThat(batchStatus(progressing)).isEqualTo("EXECUTING");

    importRunTransactions.finish(stuck, oldGeneration);
    assertThat(batchStatus(stuck)).isEqualTo("FAILED");

    var staleBatch =
        org.mockito.Mockito.mock(com.sairo.be.domain.migration.entity.ImportBatch.class);
    org.mockito.Mockito.when(staleBatch.getId()).thenReturn(stuck);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> importRunTransactions.recordFailure(staleBatch, 1, "x", false, oldGeneration))
        .isInstanceOf(
            com.sairo.be.domain.migration.service.ImportRunTransactions.StaleExecutionException
                .class);
  }

  @Test
  void 새_고객은_담당자_수집근거_이전_목적_보유기한을_기록하고_IMPORT_생성_사건을_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,01012345678,a@b.co,첫 메모");

    executeBatch(cookie, batchId);

    Map<String, Object> customer = jdbcTemplate.queryForMap("SELECT * FROM customer");
    assertThat(customer)
        .containsEntry("name", "홍길동")
        .containsEntry("phone", "010-1234-5678")
        .containsEntry("email", "a@b.co")
        .containsEntry("memo", "첫 메모")
        .containsEntry("is_corporation", false)
        .containsEntry("managing_membership_id", owner.membership().getId())
        .containsEntry("data_source", "IMPORT")
        .containsEntry("processing_basis", "LEGITIMATE_INTEREST");
    assertThat((String) customer.get("data_purpose")).isNotBlank();
    LocalDate retention = ((java.sql.Date) customer.get("retention_until")).toLocalDate();
    assertThat(retention).isAfter(LocalDate.now().plusYears(2));
    Map<String, Object> event =
        jdbcTemplate.queryForMap(
            "SELECT event_type, entity_type, creation_source, recorded_by_membership_id,"
                + " customer_id FROM entity_lifecycle_event");
    assertThat(event)
        .containsEntry("event_type", "CREATED")
        .containsEntry("entity_type", "CUSTOMER")
        .containsEntry("creation_source", "IMPORT")
        .containsEntry("recorded_by_membership_id", owner.membership().getId())
        .containsEntry("customer_id", customer.get("id"));
    Map<String, Object> link = jdbcTemplate.queryForMap("SELECT * FROM import_record_link");
    assertThat(link)
        .containsEntry("source_system", "양셀")
        .containsEntry("source_type", "CUSTOMER")
        .containsEntry("source_id", "C-1")
        .containsEntry("target_entity_type", "CUSTOMER")
        .containsEntry("target_entity_id", customer.get("id"))
        .containsEntry("batch_id", batchId);
  }

  @Test
  void 합쳐진_동호는_미리보기와_저장에_같이_반영된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyPropertyBatch(cookie, "P1,시험 매물,서울 강남구 테스트로 1 101동 303호,,30,5,2026.3.5,공실");

    mockMvc
        .perform(authedGet("/api/import-batches/" + batchId + "/preview", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rows[0].normalizedValues.propertyAddress").value("서울 강남구 테스트로 1"))
        .andExpect(jsonPath("$.rows[0].normalizedValues.propertyAddressDetail").value("101동 303호"));

    executeBatch(cookie, batchId);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT address, address_detail FROM property WHERE office_id = ?",
                owner.office().getId()))
        .containsEntry("address", "서울 강남구 테스트로 1")
        .containsEntry("address_detail", "101동 303호");
  }

  @Test
  void 새_매물은_초안으로_만들고_단위를_변환해_저장하며_IMPORT_생성_사건을_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyPropertyBatch(cookie, "P1,역삼 빌딩,서울 강남구 1,101호,30,5,2026.3.5,공실");

    executeBatch(cookie, batchId);

    Map<String, Object> property = jdbcTemplate.queryForMap("SELECT * FROM property");
    assertThat(property)
        .containsEntry("name", "역삼 빌딩")
        .containsEntry("address", "서울 강남구 1")
        .containsEntry("address_detail", "101호")
        .containsEntry("registration_stage", "DRAFT")
        .containsEntry("occupancy_status", "VACANT")
        .containsEntry("maintenance_fee_amount", 50_000L)
        .containsEntry("managing_membership_id", owner.membership().getId());
    assertThat((BigDecimal) property.get("exclusive_area_sqm")).isEqualByComparingTo("99.17");
    assertThat(property.get("move_in_date").toString()).isEqualTo("2026-03-05");
    Map<String, Object> event =
        jdbcTemplate.queryForMap(
            "SELECT event_type, entity_type, creation_source FROM entity_lifecycle_event");
    assertThat(event)
        .containsEntry("event_type", "CREATED")
        .containsEntry("entity_type", "PROPERTY")
        .containsEntry("creation_source", "IMPORT");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT c.code FROM property p JOIN property_category c ON c.id = p.category_id",
                String.class))
        .isEqualTo("COMMERCIAL_BUILDING");
  }

  @Test
  void 같은_주소의_매물이_이미_있어도_이전_매물은_등록_사유를_자동으로_남기고_만든다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    createProperty(cookie, "기존", categoryIdOf("APARTMENT"));
    jdbcTemplate.update("UPDATE property SET address = '서울 강남구 1', address_detail = '101호'");
    long batchId = readyPropertyBatch(cookie, "P1,이전 빌딩,서울 강남구 1,101호,,,,");

    executeBatch(cookie, batchId);

    assertThat(count("property")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT duplicate_override_reason FROM property WHERE name = '이전 빌딩'",
                String.class))
        .isNotBlank();
  }

  @Test
  void 오류가_있는_줄은_실패로_남기고_나머지는_반영한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId =
        readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,김철수,,이메일아님,", "C-3,,,,", "C-4,이영희,,,");

    executeBatch(cookie, batchId);

    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(2);
    assertThat(detail.get("counts").get("failed").asInt()).isEqualTo(2);
    assertThat(detail.get("failureReason").asString()).contains("2건");
    assertThat(count("customer")).isEqualTo(2);
    List<Map<String, Object>> failed =
        jdbcTemplate.queryForList(
            "SELECT source_row_number, failure_reason FROM import_row_result WHERE result ="
                + " 'FAILED' ORDER BY source_row_number");
    assertThat(failed).extracting(row -> row.get("source_row_number")).containsExactly(3, 4);
    assertThat((String) failed.get(0).get("failure_reason")).contains("INVALID_EMAIL_FORMAT");
    assertThat((String) failed.get(1).get("failure_reason")).contains("REQUIRED_VALUE_MISSING");
  }

  @Test
  void 모든_줄이_실패하면_FAILED가_되고_취소_기한이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,,,,", "C-2,,,,");

    executeBatch(cookie, batchId);

    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("status").asString()).isEqualTo("FAILED");
    assertThat(detail.get("cancellableUntil").isNull()).isTrue();
    assertThat(detail.get("counts").get("failed").asInt()).isEqualTo(2);
    assertThat(detail.get("failureReason").isNull()).isFalse();
    assertThat(count("customer")).isZero();
  }

  @Test
  void 이미_연결된_원본은_새로_만들지_않고_기존_레코드에_연결한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long first = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,김철수,,,");
    executeBatch(cookie, first);
    long second = readyCustomerBatch(cookie, "C-1,홍길동 수정,,,", "C-3,이영희,,,");

    executeBatch(cookie, second);

    assertThat(count("customer")).isEqualTo(3);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT name FROM customer WHERE id = (SELECT target_entity_id FROM"
                    + " import_record_link WHERE source_id = 'C-1')",
                String.class))
        .isEqualTo("홍길동");
    JsonNode detail = detail(cookie, second);
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(1);
    assertThat(detail.get("counts").get("skippedDuplicate").asInt()).isEqualTo(1);
    assertThat(detail.get("counts").get("skippedByReason").get("alreadyImported").asInt())
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_record_link WHERE batch_id = ?", Long.class, second))
        .isEqualTo(1);
  }

  @Test
  void 같은_파일_안에서_같은_원본_ID가_두_번_나오면_한_번만_만든다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-1,홍길동 중복,,,");

    executeBatch(cookie, batchId);

    assertThat(count("customer")).isEqualTo(1);
    JsonNode counts = detail(cookie, batchId).get("counts");
    assertThat(counts.get("succeeded").asInt()).isEqualTo(1);
    assertThat(counts.get("skippedDuplicate").asInt()).isEqualTo(1);
    assertThat(counts.get("skippedByReason").get("duplicateInFile").asInt()).isEqualTo(1);
  }

  @Test
  void 월_한도를_다_쓰면_429_IMPORT_QUOTA_EXCEEDED이고_반영된_묶음만_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    useUpMonthlyQuota(owner, 19);

    executeBatch(cookie, batchId);
    long another = readyCustomerBatch(cookie, "C-9,김철수,,,");

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + another + "/execute", "", cookie)),
        ErrorCode.IMPORT_QUOTA_EXCEEDED);
    assertThat(batchStatus(another)).isEqualTo("MAPPING");
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 월_한도는_20회로_고정되어_있다() {
    assertThat(ImportQuotaService.MONTHLY_LIMIT).isEqualTo(20);
    assertThat(ImportQuotaService.MAX_EXECUTING_PER_OFFICE).isEqualTo(2);
  }

  @Test
  void 한_사무소에서_진행_중인_실행이_2개이면_세_번째_실행은_429_RATE_LIMITED이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    forceStatus(insertExecutedBatch(owner, "busy-1"), "EXECUTING");
    forceStatus(insertExecutedBatch(owner, "busy-2"), "EXECUTING");
    long waiting = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + waiting + "/execute", "", cookie)),
        ErrorCode.RATE_LIMITED);
    assertThat(batchStatus(waiting)).isEqualTo("MAPPING");
    assertThat(count("customer")).isEqualTo(0);
  }

  @Test
  void 진행_중인_실행이_1개이면_두_번째_실행은_허용된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    forceStatus(insertExecutedBatch(owner, "busy-1"), "EXECUTING");
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    executeBatch(cookie, batchId);

    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 진행_중인_실행이_2개이면_실패분_재처리도_429_RATE_LIMITED이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    forceStatus(insertExecutedBatch(owner, "busy-1"), "EXECUTING");
    forceStatus(insertExecutedBatch(owner, "busy-2"), "EXECUTING");
    long finished = insertExecutedBatch(owner, "done-1");

    assertError(
        mockMvc.perform(
            jsonPostAs("/api/import-batches/" + finished + "/retry-failed", "", cookie)),
        ErrorCode.RATE_LIMITED);
    assertThat(batchStatus(finished)).isEqualTo("COMPLETED");
  }

  @Test
  void 취소되거나_거절된_지원_요청의_묶음은_사무소_진행_중_실행_수에_세어진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long cancelled = insertExecutedBatch(owner, "support-cancelled");
    long rejected = insertExecutedBatch(owner, "support-rejected");
    forceStatus(cancelled, "EXECUTING");
    forceStatus(rejected, "EXECUTING");
    long cancelledRequest = insertSupportRequest(owner.office().getId(), cancelled, "REQUESTED");
    long rejectedRequest = insertSupportRequest(owner.office().getId(), rejected, "REQUESTED");
    jdbcTemplate.update(
        "UPDATE import_support_request SET status = 'CANCELLED', cancelled_at = now(),"
            + " cancelled_by_membership_id = ? WHERE id = ?",
        owner.membership().getId(),
        cancelledRequest);
    jdbcTemplate.update(
        "UPDATE import_support_request SET status = 'REJECTED', rejected_at = now(),"
            + " reject_reason = '범위 초과', rejected_by_operator_id = ? WHERE id = ?",
        insertOperator(),
        rejectedRequest);
    long waiting = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + waiting + "/execute", "", cookie)),
        ErrorCode.RATE_LIMITED);
    assertThat(batchStatus(waiting)).isEqualTo("MAPPING");
  }

  @Test
  void 다른_사무소의_진행_중_실행은_이_사무소의_슬롯을_차지하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    forceStatus(insertExecutedBatch(other, "other-busy-1"), "EXECUTING");
    forceStatus(insertExecutedBatch(other, "other-busy-2"), "EXECUTING");
    forceStatus(insertExecutedBatch(other, "other-busy-3"), "EXECUTING");
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    executeBatch(cookie, batchId);

    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 유료_지원_묶음의_실행은_사무소_진행_중_실행_수에_세지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long supportOne = insertExecutedBatch(owner, "support-1");
    long supportTwo = insertExecutedBatch(owner, "support-2");
    forceStatus(supportOne, "EXECUTING");
    forceStatus(supportTwo, "EXECUTING");
    insertSupportRequest(owner.office().getId(), supportOne, "REQUESTED");
    insertSupportRequest(owner.office().getId(), supportTwo, "REQUESTED");
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    executeBatch(cookie, batchId);

    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 실제로_반영되지_않은_묶음과_유료_지원_묶음은_한도에_세지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    for (int i = 0; i < ImportQuotaService.MONTHLY_LIMIT - 1; i++) {
      long id = insertExecutedBatch(owner, "q" + i);
      jdbcTemplate.update("DELETE FROM import_record_link WHERE batch_id = ?", id);
    }
    long supported = insertExecutedBatch(owner, "s1");
    insertSupportRequest(owner.office().getId(), supported, "REQUESTED");
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    executeBatch(cookie, batchId);

    assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
  }

  @Test
  void 다른_사무소의_실행_횟수는_세지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    useUpMonthlyQuota(other, ImportQuotaService.MONTHLY_LIMIT);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    executeBatch(cookie, batchId);

    assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
  }

  @Test
  void 매핑_전이거나_이미_실행한_실행_단위는_409_INVALID_TRANSITION이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long uploaded = uploadCustomers(cookie, "C-1,홍길동,,,");
    long done = readyCustomerBatch(cookie, "C-2,김철수,,,");
    executeBatch(cookie, done);

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + uploaded + "/execute", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + done + "/execute", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 유료_이전_지원에_연결된_실행_단위는_직접_실행할_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    insertSupportRequest(owner.office().getId(), batchId, "ACCEPTED");

    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + batchId + "/execute", "", cookie)),
        ErrorCode.IMPORT_MANAGED_BY_SUPPORT);
    assertThat(count("customer")).isZero();
  }

  @Test
  void If_Match를_보내면_검사한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");

    mockMvc
        .perform(
            jsonPostAs("/api/import-batches/" + batchId + "/execute", "", cookie)
                .header("If-Match", batchVersion(batchId) + 4))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
    mockMvc
        .perform(
            jsonPostAs("/api/import-batches/" + batchId + "/execute", "", cookie)
                .header("If-Match", batchVersion(batchId)))
        .andExpect(status().isOk());
  }

  @Test
  void 실행_권한과_다른_사무소_경계를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long batchId = readyCustomerBatch(cookieOf(owner), "C-1,홍길동,,,");
    String url = "/api/import-batches/" + batchId + "/execute";

    assertError(
        mockMvc.perform(jsonPostAs(url, "", cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(jsonPostAs(url, "", cookieOf(agent))), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(jsonPostAs(url, "", null)), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/99999/execute", "", cookieOf(owner))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(count("customer")).isZero();
  }

  @Test
  void 전부_실패한_묶음도_잔여_횟수_없이_고쳐서_재처리하면_집계에_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,김철수,,이메일아님,");
    String base = "/api/import-batches/" + batchId;
    executeBatch(cookie, batchId);
    assertThat(batchStatus(batchId)).isEqualTo("FAILED");
    assertThat(remaining(cookie)).isEqualTo(20);
    useUpMonthlyQuota(owner, 20);
    assertThat(remaining(cookie)).isZero();

    mockMvc
        .perform(
            jsonPutAs(
                base + "/rows/2/correction",
                "{\"values\":{\"customerEmail\":\"fixed@example.com\"}}",
                cookie,
                null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readyToRetry").value(true));
    mockMvc.perform(jsonPostAs(base + "/retry-failed", "", cookie)).andExpect(status().isOk());
    assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(1);
    // 새 실행 한도와 같은 묶음의 재처리는 별개다. 화면의 잔여 횟수는 음수가 되지 않는다.
    LocalDate first = TimeRules.displayDate(Instant.now()).withDayOfMonth(1);
    assertThat(
            batches.countQuotaUsed(
                owner.office().getId(),
                TimeRules.startOfDisplayDay(first),
                TimeRules.startOfDisplayDay(first.plusMonths(1))))
        .isEqualTo(21);
    assertThat(remaining(cookie)).isZero();
    long next = readyCustomerBatch(cookie, "C-2,김영희,,,");
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + next + "/execute", "", cookie)),
        ErrorCode.IMPORT_QUOTA_EXCEEDED);
  }

  @Test
  void 이전_달_부분_성공_묶음은_재처리가_끝나면_마지막_실행_월에_한_번_집계된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,,,,");
    executeBatch(cookie, batchId);
    jdbcTemplate.update(
        "UPDATE import_batch SET executed_at = TIMESTAMPTZ '2025-02-01 00:00:00+09',"
            + " cancellable_until = TIMESTAMPTZ '2025-02-02 00:00:00+09' WHERE id = ?",
        batchId);
    long officeId = owner.office().getId();
    Instant january = Instant.parse("2024-12-31T15:00:00Z");
    Instant february = Instant.parse("2025-01-31T15:00:00Z");
    Instant march = Instant.parse("2025-02-28T15:00:00Z");
    assertThat(batches.countQuotaUsed(officeId, january, february)).isZero();
    assertThat(batches.countQuotaUsed(officeId, february, march)).isOne();
    assertThat(remaining(cookie)).isEqualTo(20);

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batchId + "/retry-failed", "", cookie))
        .andExpect(status().isOk());
    assertThat(count("customer")).isEqualTo(1);
    assertThat(batches.countQuotaUsed(officeId, february, march)).isZero();
    assertThat(remaining(cookie)).isEqualTo(19);
  }

  @Test
  void 실패한_줄만_같은_묶음_안에서_다시_처리하고_실행_횟수를_더_쓰지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,김철수,,이메일아님,", "C-3,이영희,,,");
    executeBatch(cookie, batchId);
    String key =
        jdbcTemplate.queryForObject("SELECT file_object_key FROM import_batch", String.class);
    objectStorage.put(
        key, customerCsv("C-1,홍길동,,,", "C-2,김철수,,fixed@example.com,", "C-3,이영희,,,"), "text/csv");
    long remainingBefore = remaining(cookie);
    long versionBefore = batchVersion(batchId);

    MvcResult result =
        mockMvc
            .perform(jsonPostAs("/api/import-batches/" + batchId + "/retry-failed", "", cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.batchId").value(batchId))
            .andExpect(jsonPath("$.status").value("EXECUTING"))
            .andExpect(jsonPath("$.officeId").value(owner.office().getId()))
            .andReturn();

    assertThat(AuthFlowSupport.json(result).get("version").longValue())
        .isEqualTo(versionBefore + 1);
    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(3);
    assertThat(detail.get("counts").get("failed").asInt()).isZero();
    assertThat(detail.get("failureReason").isNull()).isTrue();
    assertThat(count("customer")).isEqualTo(3);
    assertThat(count("import_row_result")).isEqualTo(3);
    assertThat(remaining(cookie)).isEqualTo(remainingBefore);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT email FROM customer WHERE name = '김철수'", String.class))
        .isEqualTo("fixed@example.com");
  }

  @Test
  void 재처리해도_계속_실패하면_실패_건수가_그대로이고_성공한_줄은_다시_만들지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,", "C-2,,,,");
    executeBatch(cookie, batchId);

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batchId + "/retry-failed", "", cookie))
        .andExpect(status().isOk());

    JsonNode detail = detail(cookie, batchId);
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(1);
    assertThat(detail.get("counts").get("failed").asInt()).isEqualTo(1);
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 재처리할_수_없는_상태와_실패가_없는_묶음은_409_INVALID_TRANSITION이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long uploaded = uploadCustomers(cookie, "C-1,홍길동,,,");
    long done = readyCustomerBatch(cookie, "C-2,김철수,,,");
    executeBatch(cookie, done);

    assertError(
        mockMvc.perform(
            jsonPostAs("/api/import-batches/" + uploaded + "/retry-failed", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + done + "/retry-failed", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 재처리도_유료_이전_지원_연결_권한_다른_사무소_경계를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,,,,");
    executeBatch(cookie, batchId);
    String url = "/api/import-batches/" + batchId + "/retry-failed";

    assertError(
        mockMvc.perform(jsonPostAs(url, "", cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(jsonPostAs(url, "", cookieOf(agent))), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(jsonPostAs(url, "", null)), ErrorCode.UNAUTHENTICATED);
    insertSupportRequest(owner.office().getId(), batchId, "REQUESTED");
    assertError(mockMvc.perform(jsonPostAs(url, "", cookie)), ErrorCode.IMPORT_MANAGED_BY_SUPPORT);
  }

  private long remaining(Cookie cookie) throws Exception {
    MvcResult result =
        mockMvc
            .perform(authedGet("/api/import-batches", cookie))
            .andExpect(status().isOk())
            .andReturn();
    return AuthFlowSupport.json(result).get("remainingThisMonth").longValue();
  }

  private long insertOperator() {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status,"
                + " totp_secret_encrypted) VALUES ('op-key', '운영자', 'ACTIVE', 'dummy')"
                + " RETURNING id",
            Long.class);
    return id == null ? -1 : id;
  }
}
