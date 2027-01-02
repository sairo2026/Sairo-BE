package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ContractImportIntegrationTest extends ImportIntegrationTestBase {

  private static final List<String[]> COLUMNS =
      List.of(
          new String[] {"계약번호", "contractSourceId"},
          new String[] {"매물번호", "contractPropertySourceId"},
          new String[] {"주소", "contractPropertyAddress"},
          new String[] {"상세주소", "contractPropertyAddressDetail"},
          new String[] {"거래유형", "contractDealType"},
          new String[] {"계약일", "contractSignedDate"},
          new String[] {"매매가(만원)", "contractSalePrice"},
          new String[] {"보증금(만원)", "contractDepositAmount"},
          new String[] {"월세(만원)", "contractMonthlyRentAmount"},
          new String[] {"잔금일", "contractBalanceDueDate"},
          new String[] {"시작일", "contractLeaseStartDate"},
          new String[] {"만기일", "contractLeaseEndDate"},
          new String[] {"임대인", "contractSellerName"},
          new String[] {"임대인연락처", "contractSellerPhone"},
          new String[] {"임대인고객번호", "contractSellerSourceId"},
          new String[] {"임차인", "contractBuyerName"},
          new String[] {"임차인연락처", "contractBuyerPhone"},
          new String[] {"종료여부", "contractEnded"},
          new String[] {"해지일", "contractEndedDate"});

  private final LocalDate today = TimeRules.displayDate(Instant.now());

  long upload(Cookie cookie, String... rows) throws Exception {
    List<String> header = new ArrayList<>();
    List<String> mappings = new ArrayList<>();
    for (String[] column : COLUMNS) {
      header.add(column[0]);
      mappings.add(
          "{\"sourceColumn\":\"" + column[0] + "\",\"targetField\":\"" + column[1] + "\"}");
    }
    long batchId =
        uploadBatch(cookie, "계약.csv", csvWith(String.join(",", header), rows), "CONTRACT");
    confirmMapping(
        cookie,
        batchId,
        "{\"sourceSystem\":\"양셀\",\"mappings\":[" + String.join(",", mappings) + "]}");
    return batchId;
  }

  void importBase(Cookie cookie) throws Exception {
    executeBatch(cookie, readyCustomerBatch(cookie, "C-1,홍길동,010-1111-2222,,"));
    executeBatch(
        cookie,
        readyPropertyBatch(
            cookie,
            "P1,첫째,서울 합성로 1,101호,,,,",
            "P2,둘째,서울 합성로 2,201호,,,,",
            "P3,셋째,서울 합성로 2,202호,,,,"));
  }

  String current(String id) {
    return id
        + ",P1,,,월세,"
        + today.minusDays(100)
        + ",,1000,50,"
        + today.minusDays(90)
        + ","
        + today.minusDays(90)
        + ","
        + today.plusDays(600)
        + ",홍길동,,C-1,김임차,010-3333-4444,,";
  }

  private String ended(String id, String address, String detail) {
    return id
        + ",,"
        + address
        + ","
        + detail
        + ",전세,"
        + today.minusDays(900)
        + ",,20000,,"
        + today.minusDays(880)
        + ","
        + today.minusDays(880)
        + ","
        + today.minusDays(150)
        + ",홍길동,010-1111-2222,,박임차,,예,"
        + today.minusDays(150);
  }

  private JsonNode get(Cookie cookie, String url) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn());
  }

  private long propertyOf(String sourceId) {
    Long id =
        jdbcTemplate.queryForObject(
            "SELECT target_entity_id FROM import_record_link WHERE source_type = 'PROPERTY'"
                + " AND source_id = ?",
            Long.class,
            sourceId);
    return id == null ? -1 : id;
  }

  @Test
  void 매물과_고객을_이어_저장하고_실패한_줄만_고쳐_다시_처리하며_합계를_맞춘다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    importBase(cookie);
    insertOffer(propertyOf("P1"), "MONTHLY", "AVAILABLE", null, 10_000_000L, 500_000L);
    long batchId =
        upload(
            cookie,
            current("K-1"),
            ended("K-2", "서울 합성로 2", "201호"),
            ended("K-3", "없는 주소", ""),
            ended("K-4", "서울 합성로 2", ""));

    JsonNode preview = get(cookie, "/api/import-batches/" + batchId + "/preview?page=0&size=25");
    assertThat(preview.get("summary").get("errorRowCount").asInt()).isEqualTo(2);
    assertThat(preview.get("rows").get(0).get("relationMatches")).hasSize(2);
    assertThat(preview.get("rows").get(0).get("relationMatches").get(0).get("targetId").longValue())
        .isEqualTo(propertyOf("P1"));
    assertThat(preview.get("rows").get(1).get("warnings").toString())
        .contains("CUSTOMER_NOT_LINKED");
    assertThat(preview.get("rows").get(2).get("warnings").toString())
        .contains("PROPERTY_NOT_FOUND");
    assertThat(preview.get("rows").get(3).get("warnings").toString())
        .contains("PROPERTY_AMBIGUOUS");

    executeBatch(cookie, batchId);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT contract_status FROM contract ORDER BY id", String.class))
        .containsExactly("SIGNED", "ENDED");
    assertThat(jdbcTemplate.queryForObject("SELECT status FROM property_offer", String.class))
        .isEqualTo("AVAILABLE");
    assertThat(count("task")).isZero();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT to_status FROM contract_status_history h JOIN contract c"
                    + " ON c.id = h.contract_id WHERE c.contract_status = 'ENDED'"
                    + " AND h.track = 'CONTRACT' ORDER BY h.effective_at",
                String.class))
        .containsExactly("SIGNED", "ENDED");

    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-batches/" + batchId + "/rows/5/correction",
                "{\"values\":{\"contractPropertyAddressDetail\":\"202호\"}}",
                cookie,
                batchVersion(batchId)))
        .andExpect(status().isOk());
    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batchId + "/retry-failed", "", cookie))
        .andExpect(status().isOk());
    assertThat(count("contract")).isEqualTo(3);

    mockMvc
        .perform(authedGet("/api/import-batches/" + batchId + "/reconciliation", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.matched").value(true))
        .andExpect(jsonPath("$.rows.succeeded").value(3))
        .andExpect(jsonPath("$.rows.failed").value(1))
        .andExpect(jsonPath("$.savedRecords").value(3))
        .andExpect(jsonPath("$.contracts[*].dealType", contains("JEONSE", "MONTHLY")))
        .andExpect(jsonPath("$.contracts[0].sourceRows").value(2))
        .andExpect(jsonPath("$.contracts[0].endedContracts").value(2))
        .andExpect(jsonPath("$.contracts[0].sellerLinked").value(2))
        .andExpect(jsonPath("$.contracts[0].saved.depositAmount").value(400_000_000))
        .andExpect(jsonPath("$.contracts[1].buyerLinked").value(0))
        .andExpect(jsonPath("$.contracts[1].source.monthlyRentAmount").value(500_000));
  }

  @Test
  void 같은_계약은_번호가_없어도_다시_만들지_않고_취소하면_계약만_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    importBase(cookie);
    long first = upload(cookie, current("K-1"), current(""));
    executeBatch(cookie, first);
    assertThat(count("contract")).isEqualTo(1);
    long second = upload(cookie, current("K-1"), current(""));
    executeBatch(cookie, second);
    assertThat(count("contract")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT skip_reason FROM import_row_result WHERE skip_reason IS NOT NULL"
                    + " ORDER BY batch_id, source_row_number",
                String.class))
        .containsExactly("DUPLICATE_IN_FILE", "ALREADY_IMPORTED", "DUPLICATE_EXISTING");

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + first + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelledCount").value(1));
    for (String table :
        List.of("contract", "contract_party", "contract_revision", "contract_status_history")) {
      assertThat(count(table)).as(table).isZero();
    }
    assertThat(count("property")).isEqualTo(3);
    assertThat(count("customer")).isEqualTo(1);
  }

  String upcoming(String id) {
    return id
        + ",P2,,,월세,"
        + today.minusDays(10)
        + ",,1000,50,"
        + today.plusDays(20)
        + ","
        + today.plusDays(20)
        + ","
        + today.plusDays(700)
        + ",홍길동,,C-1,박임차,010-5555-6666,,";
  }

  List<String> contractTasks() {
    return jdbcTemplate.queryForList(
        "SELECT t.source_type || ' ' || t.status || ' ' || (t.due_date - CAST(? AS date)) FROM"
            + " task t ORDER BY t.source_type",
        String.class,
        java.sql.Date.valueOf(today));
  }

  List<String> upcomingTasks() {
    return List.of("CONTRACT_BALANCE TODO 20");
  }

  @Test
  void 가져올_때_이미_지난_잔금은_업무로_만들지_않고_취소하면_만든_업무도_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    importBase(cookie);
    long batchId = upload(cookie, current("K-1"), upcoming("K-2"));
    executeBatch(cookie, batchId);
    assertThat(count("contract")).isEqualTo(2);
    assertThat(contractTasks()).isEqualTo(upcomingTasks());

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batchId + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelledCount").value(2));
    assertThat(count("contract")).isZero();
    assertThat(contractTasks()).isEmpty();
  }

  @Test
  void 가져온_뒤_고친_계약은_취소해도_남는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    importBase(cookie);
    long batchId = upload(cookie, current("K-1"), ended("K-2", "서울 합성로 2", "201호"));
    executeBatch(cookie, batchId);
    jdbcTemplate.update("UPDATE contract SET version = 2 WHERE contract_status = 'SIGNED'");

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batchId + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelledCount").value(1))
        .andExpect(jsonPath("$.notCancelled[0].reason").value("FOLLOW_UP_EDIT"));
    assertThat(count("contract")).isEqualTo(1);
  }

  @Test
  void 보조원과_다른_사무소는_계약을_가져오거나_대사를_볼_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + deputy.membership().getId(),
                "{\"allowed\":true}",
                cookie,
                null))
        .andExpect(status().isOk());
    assertError(
        mockMvc.perform(
            uploadRequest(cookieOf(deputy), "계약.csv", csvWith("계약번호,임차인", "1,김임차"), "CONTRACT")),
        ErrorCode.FORBIDDEN);
    mockMvc
        .perform(authedGet("/api/import-batches", cookieOf(deputy)))
        .andExpect(jsonPath("$.targetTypes", contains("CUSTOMER", "PROPERTY")));
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.targetTypes", contains("CUSTOMER", "PROPERTY", "CONTRACT")));

    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,,,");
    String url = "/api/import-batches/" + batchId + "/reconciliation";
    mockMvc.perform(authedGet(url, cookie)).andExpect(jsonPath("$.executed").value(false));
    executeBatch(cookie, batchId);
    mockMvc.perform(authedGet(url, cookie)).andExpect(jsonPath("$.matched").value(true));
    assertError(
        mockMvc.perform(authedGet(url, cookieOf(newStaff(OfficeMembershipRole.OWNER)))),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 끝났는지_적히지_않았거나_종료일을_알_수_없는_계약은_저장하지_않고_확인을_받는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    importBase(cookie);
    long batchId =
        uploadBatch(
            cookie,
            "계약.csv",
            csvWith(
                "계약번호,매물번호,거래유형,계약일,보증금(만원),시작일,만기일,임대인,임차인,종료여부",
                lease("K-1", "P1", 900, today.minusDays(150), ""),
                lease("K-2", "P2", 900, today.minusDays(150), "예"),
                lease("K-3", "P3", 100, today.plusDays(300), "예"),
                lease("K-4", "P1", 100, today.plusDays(300), "아니오")),
            "CONTRACT");
    confirmMapping(
        cookie,
        batchId,
        "{\"sourceSystem\":\"양셀\",\"mappings\":["
            + String.join(
                ",",
                map("계약번호", "contractSourceId"),
                map("매물번호", "contractPropertySourceId"),
                map("거래유형", "contractDealType"),
                map("계약일", "contractSignedDate"),
                map("보증금(만원)", "contractDepositAmount"),
                map("시작일", "contractLeaseStartDate"),
                map("만기일", "contractLeaseEndDate"),
                map("임대인", "contractSellerName"),
                map("임차인", "contractBuyerName"),
                map("종료여부", "contractEnded"))
            + "]}");

    JsonNode rows =
        get(cookie, "/api/import-batches/" + batchId + "/preview?page=0&size=25").get("rows");
    assertThat(rows.get(0).get("warnings").toString()).contains("CONTRACT_END_UNCLEAR");
    assertThat(rows.get(1).get("warnings").toString()).contains("CONTRACT_END_DATE_REQUIRED");
    assertThat(rows.get(2).get("warnings").toString()).contains("CONTRACT_END_DATE_REQUIRED");
    executeBatch(cookie, batchId);

    assertThat(contracts()).containsExactly("SIGNED " + today.plusDays(300));

    String url = "/api/import-batches/" + batchId;
    for (String body :
        List.of(
            "{\"source\":\"TERM\"}",
            "{\"source\":\"TERM\",\"rowNumbers\":null}",
            "{\"source\":\"TERM\",\"rowNumbers\":[]}",
            "{\"source\":\"TERM\",\"rowNumbers\":[null]}")) {
      assertError(
          mockMvc.perform(jsonPostAs(url + "/rows/contract-end-dates", body, cookie)),
          ErrorCode.INVALID_REQUEST);
    }
    mockMvc
        .perform(
            jsonPostAs(
                url + "/rows/contract-end-dates",
                "{\"source\":\"TERM\",\"rowNumbers\":[3,4]}",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.applied").value(1))
        .andExpect(jsonPath("$.skipped").value(1));
    mockMvc.perform(jsonPostAs(url + "/retry-failed", "", cookie)).andExpect(status().isOk());
    assertThat(contracts())
        .containsExactly("SIGNED " + today.plusDays(300), "ENDED " + today.minusDays(150));

    mockMvc
        .perform(
            jsonPutAs(
                url + "/rows/4/correction",
                "{\"values\":{\"contractEndedDate\":\"" + today.minusDays(3) + "\"}}",
                cookie,
                null))
        .andExpect(status().isOk());
    mockMvc.perform(jsonPostAs(url + "/retry-failed", "", cookie)).andExpect(status().isOk());
    assertThat(contracts()).hasSize(3).contains("ENDED " + today.plusDays(300));
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT (effective_at AT TIME ZONE 'Asia/Seoul')::date::text"
                    + " FROM contract_status_history WHERE to_status = 'ENDED'"
                    + " AND track = 'CONTRACT' ORDER BY id",
                String.class))
        .containsExactly(today.minusDays(150).toString(), today.minusDays(3).toString());
  }

  private List<String> contracts() {
    return jdbcTemplate.queryForList(
        "SELECT contract_status || ' ' || lease_end_date FROM contract ORDER BY id", String.class);
  }

  private String lease(String id, String property, int signed, LocalDate end, String ended) {
    return String.join(
        ",",
        id,
        property,
        "전세",
        today.minusDays(signed).toString(),
        "20000",
        today.minusDays(signed - 20L).toString(),
        end.toString(),
        "홍길동",
        "박임차",
        ended);
  }

  private static String map(String column, String field) {
    return "{\"sourceColumn\":\"" + column + "\",\"targetField\":\"" + field + "\"}";
  }

  @Test
  void 보조원으로_바뀐_직원은_자기가_가져온_계약을_보거나_취소할_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    importBase(boss);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long batchId = upload(cookieOf(agent), current("K-1"));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-batches/"
                    + batchId
                    + "/execute?managingMembershipId="
                    + owner.membership().getId(),
                "",
                cookieOf(agent)))
        .andExpect(status().isOk());
    assertThat(count("contract")).isEqualTo(1);
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'DEPUTY', version = version + 1 WHERE id = ?",
        agent.membership().getId());
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + agent.membership().getId(),
                "{\"allowed\":true}",
                boss,
                null))
        .andExpect(status().isOk());
    StaffPrincipal before = agent.principal();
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

    mockMvc.perform(authedGet("/api/import-batches", demoted)).andExpect(status().isOk());
    for (String path : List.of("", "/preview?page=0&size=25", "/rows", "/reconciliation")) {
      assertError(
          mockMvc.perform(authedGet("/api/import-batches/" + batchId + path, demoted)),
          ErrorCode.FORBIDDEN);
    }
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + batchId + "/cancel", "", demoted)),
        ErrorCode.FORBIDDEN);
    assertThat(count("contract")).isEqualTo(1);
  }

  @Test
  void 연결하지_않은_열은_계약_메모에_남고_실행_전에_알려_준다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    importBase(cookie);
    List<String> header = new ArrayList<>();
    List<String> mappings = new ArrayList<>();
    for (String[] column : COLUMNS) {
      header.add(column[0]);
      mappings.add(
          "{\"sourceColumn\":\"" + column[0] + "\",\"targetField\":\"" + column[1] + "\"}");
    }
    long batchId =
        uploadBatch(
            cookie,
            "계약.csv",
            csvWith(
                String.join(",", header) + ",특이사항",
                current("K-1") + ",합성 특약",
                ended("K-2", "서울 합성로 2", "202호") + "," + "긴".repeat(2_001)),
            "CONTRACT");
    confirmMapping(
        cookie,
        batchId,
        "{\"sourceSystem\":\"양셀\",\"mappings\":[" + String.join(",", mappings) + "]}");

    JsonNode columns =
        get(cookie, "/api/import-batches/" + batchId + "/preservation").get("columns");
    JsonNode last = columns.get(columns.size() - 1);
    assertThat(last.get("sourceColumn").asString()).isEqualTo("특이사항");
    assertThat(last.get("disposition").asString()).isEqualTo("EXTRA_INFO");
    assertThat(last.get("nonEmptyRows").asInt()).isEqualTo(2);

    executeBatch(cookie, batchId);
    assertThat(jdbcTemplate.queryForList("SELECT memo FROM contract", String.class))
        .singleElement()
        .asString()
        .contains("특이사항: 합성 특약");
    assertThat(
            get(cookie, "/api/import-batches/" + batchId + "/rows?outcome=FAILED")
                .get("rows")
                .get(0)
                .get("issues")
                .get(0)
                .get("code")
                .asString())
        .isEqualTo("EXTRA_INFO_TOO_LONG");
  }
}
