package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportPropertyActivationService;
import com.sairo.be.domain.migration.service.ImportRunService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
@TestPropertySource(properties = "sairo.work.assigned-edit-only=true")
class ImportPropertyActivationIntegrationTest extends ImportIntegrationTestBase {
  @Autowired private ImportPropertyActivationService activation;
  @Autowired private ImportRunService runs;

  @Test
  void 실행_중에_사무소_쓰기가_제한되면_저장과_일괄_활성화를_멈춘다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long finished = readyPropertyBatch(cookie, "P-1,주소없음,,,,,,");
    executeBatch(cookie, finished);
    long property =
        jdbcTemplate.queryForObject(
            "SELECT id FROM property WHERE office_id = ?", Long.class, office);
    long version =
        jdbcTemplate.queryForObject(
            "SELECT version FROM property WHERE id = ?", Long.class, property);
    long waiting = readyCustomerBatch(cookie, "C-1,합성고객,01011112222,,");
    forceStatus(waiting, "EXECUTING");
    jdbcTemplate.update("DELETE FROM subscription WHERE office_id = ?", office);
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, pre_payment_since) VALUES (?, 'SOLO',"
            + " 'PRE_PAYMENT', now())",
        office);
    var principal =
        new StaffPrincipal(
            owner.user().getId(), owner.membership().getId(), office, "대표", StaffRole.OWNER);

    runs.run(waiting, principal, false, null, null);
    assertThat(batchStatus(waiting)).isEqualTo("FAILED");
    assertThat(count("customer")).isZero();

    JsonNode body =
        new ObjectMapper()
            .readTree(
                "{\"confirm\":true,\"items\":[{\"propertyId\":"
                    + property
                    + ",\"version\":"
                    + version
                    + ",\"address\":\"시험로 1\"}]}");
    assertThatThrownBy(() -> activation.activate(principal, finished, body))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.OFFICE_WRITE_RESTRICTED));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT registration_stage FROM property WHERE id = ?", String.class, property))
        .isEqualTo("DRAFT");
  }

  @Test
  void 실행_전_대표_기본값만_조회하고_활성화는_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = uploadProperties(cookie, "P-1,미실행,시험로 1,,,,,");
    String url = activationUrl(batch);
    for (String stage : new String[] {"UPLOADED", "MAPPING", "PREVIEW"}) {
      forceStatus(batch, stage);
      mockMvc
          .perform(authedGet(url, cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.defaultManagingMembershipId").value(owner.membership().getId()))
          .andExpect(jsonPath("$.activeCount").value(0))
          .andExpect(jsonPath("$.draftCount").value(0))
          .andExpect(jsonPath("$.totalElements").value(0))
          .andExpect(jsonPath("$.hasNext").value(false))
          .andExpect(jsonPath("$.items.length()").value(0));
      String body = "{\"confirm\":true,\"items\":[{\"propertyId\":1,\"version\":1}]}";
      assertError(mockMvc.perform(jsonPostAs(url, body, cookie)), ErrorCode.INVALID_TRANSITION);
    }
    assertThat(count("property")).isZero();
  }

  @Test
  void 대표를_담당자로_주소가_있는_30건을_자동_활성화하고_가격과_면적이_없어도_후보로_조회한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    String[] rows =
        IntStream.rangeClosed(1, 30)
            .mapToObj(i -> "P-" + i + ",합성시험매물" + i + ",시험로 " + i + ",,,,,")
            .toArray(String[]::new);
    long batch = readyPropertyBatch(cookie, rows);
    executeBatch(cookie, batch);
    String url = activationUrl(batch);
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeCount").value(30))
        .andExpect(jsonPath("$.draftCount").value(0))
        .andExpect(jsonPath("$.hasNext").value(true))
        .andExpect(jsonPath("$.items.length()").value(25))
        .andExpect(jsonPath("$.defaultManagingMembershipId").value(owner.membership().getId()));
    mockMvc
        .perform(authedGet(url + "?page=1", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(5))
        .andExpect(jsonPath("$.hasNext").value(false));
    assertThat(
            jdbcTemplate.queryForList(
                """
                SELECT name FROM property WHERE office_id = ? AND managing_membership_id = ?
                  AND registration_stage = 'ACTIVE' AND exclusive_area_sqm IS NULL AND common_area_sqm IS NULL
                  AND supply_area_sqm IS NULL AND land_area_sqm IS NULL AND gross_floor_area_sqm IS NULL
                  AND NOT EXISTS (SELECT 1 FROM property_offer o WHERE o.property_id = property.id)
                """,
                String.class,
                owner.office().getId(),
                owner.membership().getId()))
        .containsExactlyInAnyOrderElementsOf(
            IntStream.rangeClosed(1, 30).mapToObj(i -> "합성시험매물" + i).toList());
    mockMvc
        .perform(
            authedGet(
                "/api/properties?searchScope=VISIT&registrationStage=ACTIVE&keyword=합성시험매물&page=1",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(30));
    long repeated = readyPropertyBatch(cookie, rows);
    executeBatch(cookie, repeated);
    assertThat(count("property")).isEqualTo(30);
    mockMvc
        .perform(authedGet(activationUrl(repeated), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 직원의_3000건은_마지막_페이지와_방문_후보까지_일치하고_재실행은_기존_담당자를_보존한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var cookie = cookieOf(agent);
    String[] rows =
        IntStream.rangeClosed(1, 3000)
            .mapToObj(i -> "REC-" + i + ",대량합성매물" + i + ",합성시험로 " + i + ",,,,,")
            .toArray(String[]::new);
    long batch = readyPropertyBatch(cookie, rows);
    executeBatch(cookie, batch);
    var first = detail(cookie, batch).get("counts");
    assertThat(first.get("succeeded").asInt()).isEqualTo(3000);
    assertThat(first.get("failed").asInt()).isZero();
    mockMvc
        .perform(authedGet(activationUrl(batch) + "?page=119", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeCount").value(3000))
        .andExpect(jsonPath("$.draftCount").value(0))
        .andExpect(jsonPath("$.items.length()").value(25))
        .andExpect(jsonPath("$.hasNext").value(false));
    var representative = cookieOf(owner);
    mockMvc
        .perform(
            authedGet(
                "/api/properties?searchScope=VISIT&registrationStage=ACTIVE&keyword=대량합성매물&page=1",
                representative))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(3000));
    long repeated = readyPropertyBatch(representative, rows);
    executeBatch(representative, repeated);
    var second = detail(representative, repeated).get("counts");
    assertThat(second.get("succeeded").asInt()).isZero();
    assertThat(second.get("skippedDuplicate").asInt()).isEqualTo(3000);
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM property WHERE office_id = ? AND registration_stage='ACTIVE'
                AND managing_membership_id=? AND exclusive_area_sqm IS NULL AND common_area_sqm IS NULL
                AND supply_area_sqm IS NULL AND land_area_sqm IS NULL AND gross_floor_area_sqm IS NULL
                """,
                Long.class,
                owner.office().getId(),
                agent.membership().getId()))
        .isEqualTo(3000L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id = ?",
                Long.class,
                owner.office().getId()))
        .isEqualTo(3000L);
  }

  @Test
  void 목록은_같은_사무소와_배치만_보이고_미리보기와_부분_처리와_재시도를_구분한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long batch = readyPropertyBatch(cookie, "P-1,첫초안,,,,,,", "P-2,둘째초안,,,,,,");
    executeBatch(cookie, batch);
    String url = activationUrl(batch);
    assertError(mockMvc.perform(authedGet(url, cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    JsonNode page =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet(url, cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draftCount").value(2))
                .andExpect(jsonPath("$.items[0].reason").value("ADDRESS_REQUIRED"))
                .andReturn());
    var first = page.get("items").get(0);
    var second = page.get("items").get(1);
    long id = first.get("propertyId").longValue();
    long external = createProperty(cookie, "다른경로", categoryIdOf("APARTMENT"));
    String items =
        """
        [{"propertyId":%d,"version":%d,"address":"시험로 10"},
         {"propertyId":%d,"version":%d},
         {"propertyId":%d,"version":1}]
        """
            .formatted(
                id,
                first.get("version").longValue(),
                second.get("propertyId").longValue(),
                second.get("version").longValue(),
                external);
    String preview = "{\"confirm\":false,\"items\":" + items + "}";
    String apply = preview.replace("false", "true");
    mockMvc
        .perform(jsonPostAs(url, preview, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("READY"))
        .andExpect(jsonPath("$.items[1].status").value("ADDRESS_REQUIRED"))
        .andExpect(jsonPath("$.items[2].status").value("RESOURCE_NOT_FOUND"));
    assertThat(propertyVersion(id)).isEqualTo(first.get("version").longValue());
    mockMvc
        .perform(jsonPostAs(url, apply, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("ACTIVATED"))
        .andExpect(jsonPath("$.items[1].status").value("ADDRESS_REQUIRED"))
        .andExpect(jsonPath("$.items[2].status").value("RESOURCE_NOT_FOUND"));
    mockMvc
        .perform(jsonPostAs(url, apply, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("ALREADY_ACTIVE"));
    assertThat(propertyVersion(id)).isEqualTo(first.get("version").longValue() + 1);
    assertError(
        mockMvc.perform(jsonPostAs(url, preview.replace("false", "\"true\""), cookie)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 빈_주소만_두_페이지에서_선택해_미리보고_보완해도_기존_담당자와_원본은_보존된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    String[] rows =
        IntStream.rangeClosed(1, 50)
            .mapToObj(i -> "A-" + i + ",주소보완합성" + i + ",,,,,,")
            .toArray(String[]::new);
    long batch = readyPropertyBatch(cookie, rows);
    executeBatch(cookie, batch);
    String url = activationUrl(batch);
    var selected = new ArrayList<String>();
    for (int page = 0; page < 2; page++) {
      JsonNode list =
          AuthFlowSupport.json(
              mockMvc
                  .perform(authedGet(url + "?page=" + page, cookie))
                  .andExpect(status().isOk())
                  .andExpect(jsonPath("$.draftCount").value(50))
                  .andExpect(jsonPath("$.items.length()").value(25))
                  .andReturn());
      for (JsonNode item : list.get("items")) {
        assertThat(item.get("reason").asString()).isEqualTo("ADDRESS_REQUIRED");
        long id = item.get("propertyId").longValue();
        long version = item.get("version").longValue();
        selected.add(
            """
            {"propertyId":%d,"version":%d,"address":"가상로 %d"}
            """
                .formatted(id, version, id));
      }
    }
    String preview =
        """
        {"confirm":false,"items":[%s]}
        """
            .formatted(String.join(",", selected));
    mockMvc
        .perform(jsonPostAs(url, preview, cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.items[?(@.status == 'READY')]").value(org.hamcrest.Matchers.hasSize(50)));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id=? AND address IS NULL AND"
                    + " registration_stage='DRAFT' AND managing_membership_id=?",
                Long.class,
                owner.office().getId(),
                owner.membership().getId()))
        .isEqualTo(50L);
    String apply = preview.replace("false", "true");
    mockMvc
        .perform(jsonPostAs(url, apply, cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.items[?(@.status == 'ACTIVATED')]")
                .value(org.hamcrest.Matchers.hasSize(50)));
    mockMvc
        .perform(jsonPostAs(url, apply, cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.items[?(@.status == 'ALREADY_ACTIVE')]")
                .value(org.hamcrest.Matchers.hasSize(50)));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property p JOIN import_record_link l ON"
                    + " l.office_id=p.office_id AND l.target_entity_id=p.id WHERE l.batch_id=? AND"
                    + " l.source_type='PROPERTY' AND p.address=('가상로 ' || p.id) AND"
                    + " p.registration_stage='ACTIVE' AND p.managing_membership_id=?",
                Long.class,
                batch,
                owner.membership().getId()))
        .isEqualTo(50L);
    mockMvc
        .perform(
            authedGet(
                "/api/properties?searchScope=VISIT&registrationStage=ACTIVE&keyword=주소보완합성",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(50));

    assertThat(editedFields(owner.office().getId()))
        .hasSize(50)
        .containsOnly("address,registrationStage");
    var activated = new ArrayList<String>();
    for (int page = 0; page < 2; page++) {
      for (JsonNode item : activationPage(cookie, batch, page).get("items")) {
        assertThat(item.get("undoable").booleanValue()).isTrue();
        activated.add(
            undoItem(item.get("propertyId").longValue(), item.get("version").longValue()));
      }
    }
    assertThat(statuses(undo(cookie, batch, false, activated))).hasSize(50).containsOnly("READY");
    assertThat(activationPage(cookie, batch, 0).get("activeCount").asInt()).isEqualTo(50);
    assertThat(statuses(undo(cookie, batch, true, activated))).hasSize(50).containsOnly("RESTORED");
    assertThat(statuses(undo(cookie, batch, true, activated)))
        .hasSize(50)
        .containsOnly("ALREADY_DRAFT");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id=? AND address IS NULL AND"
                    + " registration_stage='DRAFT' AND managing_membership_id=?",
                Long.class,
                owner.office().getId(),
                owner.membership().getId()))
        .isEqualTo(50L);
    assertThat(editedFields(owner.office().getId())).hasSize(100);
  }

  @Test
  void 되돌리기는_채운_뒤_고치거나_연결한_매물을_건드리지_않고_다시_채울_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch =
        readyPropertyBatch(
            cookie, "U-1,되돌림,,,,,,", "U-2,고친매물,,,,,,", "U-3,연결매물,,,,,,", "U-4,원래주소,가상로 400,,,,,");
    executeBatch(cookie, batch);
    JsonNode items = activationPage(cookie, batch, 0).get("items");
    List<String> fills = new ArrayList<>();
    List<Long> ids = new ArrayList<>();
    for (JsonNode item : items) {
      long id = item.get("propertyId").longValue();
      ids.add(id);
      if (item.get("registrationStage").asString().equals("DRAFT")) {
        fills.add(fillItem(id, item.get("version").longValue(), "가상로 " + id, null));
      } else {
        assertThat(item.get("undoable").booleanValue()).isFalse();
      }
    }
    assertThat(statuses(activate(cookie, batch, true, fills))).hasSize(3).containsOnly("ACTIVATED");
    long edited = ids.get(1);
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/properties/" + edited,
                "{\"memo\":\"합성 메모\"}",
                cookie,
                propertyVersion(edited)))
        .andExpect(status().isOk());
    long customer = createCustomer(cookie, "합성관심", null, owner.membership().getId());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/" + customer + "/property-interests",
                "{\"propertyId\":" + ids.get(2) + ",\"startDate\":\"2026-09-05\"}",
                cookie))
        .andExpect(status().isCreated());
    List<String> undo = ids.stream().map(id -> undoItem(id, propertyVersion(id))).toList();

    for (boolean confirm : new boolean[] {false, true}) {
      assertThat(statuses(undo(cookie, batch, confirm, undo)))
          .containsExactly(
              confirm ? "RESTORED" : "READY", "FOLLOW_UP_EDIT", "IN_USE", "NOT_ACTIVATED_HERE");
    }
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT registration_stage || ':' || (address IS NULL) FROM property"
                    + " WHERE office_id = ? ORDER BY id",
                String.class,
                owner.office().getId()))
        .containsExactly("DRAFT:true", "ACTIVE:false", "ACTIVE:false", "ACTIVE:false");

    long restored = ids.getFirst();
    long stale = propertyVersion(restored);
    String refill = fillItem(restored, stale, "가상로 다시", null);
    assertThat(statuses(activate(cookie, batch, true, List.of(refill))))
        .containsExactly("ACTIVATED");
    assertThat(statuses(undo(cookie, batch, true, List.of(undoItem(restored, stale)))))
        .containsExactly("VERSION_CONFLICT");
    assertThat(
            statuses(
                undo(cookie, batch, true, List.of(undoItem(restored, propertyVersion(restored))))))
        .containsExactly("RESTORED");
  }

  @Test
  void 주소를_채운_50건에서_사람이_고친_주소는_화면이_옛_버전이든_새_버전이든_되돌리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch =
        readyPropertyBatch(
            cookie,
            IntStream.rangeClosed(1, 50)
                .mapToObj(i -> "E-" + i + ",직접수정합성" + i + ",,,,,,")
                .toArray(String[]::new));
    executeBatch(cookie, batch);
    List<String> fills = new ArrayList<>();
    List<Long> ids = new ArrayList<>();
    for (int page = 0; page < 2; page++) {
      for (JsonNode item : activationPage(cookie, batch, page).get("items")) {
        long id = item.get("propertyId").longValue();
        ids.add(id);
        fills.add(fillItem(id, item.get("version").longValue(), "가상로 " + id, null));
      }
    }
    assertThat(statuses(activate(cookie, batch, true, fills)))
        .hasSize(50)
        .containsOnly("ACTIVATED");
    List<String> seenBeforeEdit = new ArrayList<>();
    for (long id : ids) {
      seenBeforeEdit.add(undoItem(id, propertyVersion(id)));
    }
    List<Long> corrected = ids.subList(0, 10);
    for (long id : corrected) {
      mockMvc
          .perform(
              jsonPatchAs(
                  "/api/properties/" + id,
                  "{\"address\":\"직접 고친 주소 " + id + "\"}",
                  cookie,
                  propertyVersion(id)))
          .andExpect(status().isOk());
    }

    assertThat(statuses(undo(cookie, batch, false, seenBeforeEdit)).subList(0, 10))
        .containsOnly("VERSION_CONFLICT");
    List<String> result = statuses(undo(cookie, batch, true, seenBeforeEdit));
    assertThat(result.subList(0, 10)).containsOnly("VERSION_CONFLICT");
    assertThat(result.subList(10, 50)).containsOnly("RESTORED");
    List<String> seenAfterEdit =
        corrected.stream().map(id -> undoItem(id, propertyVersion(id))).toList();
    assertThat(statuses(undo(cookie, batch, true, seenAfterEdit)))
        .hasSize(10)
        .containsOnly("FOLLOW_UP_EDIT");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id = ? AND registration_stage ="
                    + " 'ACTIVE' AND address = '직접 고친 주소 ' || id",
                Long.class,
                owner.office().getId()))
        .isEqualTo(10L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id = ? AND registration_stage = 'DRAFT'"
                    + " AND address IS NULL",
                Long.class,
                owner.office().getId()))
        .isEqualTo(40L);
  }

  @Test
  void 고른_매물끼리_주소가_같으면_미리보기에서_알리고_사유를_보내면_채우고_되돌린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch =
        readyPropertyBatch(cookie, "D-1,가,,101호,,,,", "D-2,나,,101호,,,,", "D-3,다,,102호,,,,");
    executeBatch(cookie, batch);
    List<String> same = new ArrayList<>();
    List<String> explained = new ArrayList<>();
    for (JsonNode item : activationPage(cookie, batch, 0).get("items")) {
      long id = item.get("propertyId").longValue();
      long version = item.get("version").longValue();
      same.add(fillItem(id, version, "가상로 7", null));
      explained.add(fillItem(id, version, "가상로  7", "같은 호실 별도 접수"));
    }

    JsonNode preview = activate(cookie, batch, false, same);
    assertThat(statuses(preview)).containsExactly("READY", "INVALID_REQUEST", "READY");
    assertThat(preview.get("items").get(1).get("reason").asString()).isEqualTo("DUPLICATE_ADDRESS");
    assertThat(statuses(activate(cookie, batch, false, explained))).containsOnly("READY");
    assertThat(statuses(activate(cookie, batch, true, explained))).containsOnly("ACTIVATED");
    List<String> undo = new ArrayList<>();
    for (JsonNode item : activationPage(cookie, batch, 0).get("items")) {
      undo.add(undoItem(item.get("propertyId").longValue(), item.get("version").longValue()));
    }
    assertThat(statuses(undo(cookie, batch, true, undo))).containsOnly("RESTORED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id = ? AND address IS NULL"
                    + " AND address_detail IS NOT NULL AND duplicate_override_reason IS NULL",
                Long.class,
                owner.office().getId()))
        .isEqualTo(3L);
  }

  @Test
  void 되돌리기도_다른_사무소와_권한을_잃은_직원에게는_열리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long batch = readyPropertyBatch(member, "O-1,권한확인,,,,,,");
    executeBatch(member, batch);
    JsonNode item = activationPage(member, batch, 0).get("items").get(0);
    long id = item.get("propertyId").longValue();
    activate(
        member, batch, true, List.of(fillItem(id, item.get("version").longValue(), "가상로 9", null)));
    String body = body(true, List.of(undoItem(id, propertyVersion(id))));
    String url = activationUrl(batch) + "/undo";

    assertError(
        mockMvc.perform(jsonPostAs(url, body, cookieOf(newStaff(OfficeMembershipRole.OWNER)))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPostAs(url, body, cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT)))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs(url, body.replace("}]}", ",\"address\":\"가\"}]}"), member)),
        ErrorCode.INVALID_REQUEST);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + agent.membership().getId(),
                "{\"allowed\":false}",
                boss,
                null))
        .andExpect(status().isOk());
    assertError(mockMvc.perform(jsonPostAs(url, body, member)), ErrorCode.FORBIDDEN);
    assertThat(activationPage(boss, batch, 0).get("activeCount").asInt()).isEqualTo(1);
  }

  @Test
  void 다른_직원이_담당하는_매물은_공유받기_전에는_올린_직원도_활성화하거나_되돌리지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var uploader = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(uploader);
    long batch = readyPropertyBatch(member, "G-1,담당다름,,,,,,", "G-2,공유받음,,,,,,");
    executeBatch(member, batch);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE office_id = ?",
        manager.membership().getId(),
        owner.office().getId());
    JsonNode items = activationPage(member, batch, 0).get("items");
    assertThat(items.get(0).get("reason").asString()).isEqualTo("MANAGER_UNAVAILABLE");
    long other = items.get(0).get("propertyId").longValue();
    long shared = items.get(1).get("propertyId").longValue();
    List<String> fill = List.of(fillItem(other, propertyVersion(other), "가상로 1", null));

    for (boolean confirm : new boolean[] {false, true}) {
      JsonNode denied = activate(member, batch, confirm, fill);
      assertThat(statuses(denied)).containsExactly("MANAGER_UNAVAILABLE");
      assertThat(denied.get("items").get(0).get("reason").asString()).isEqualTo("EDIT_NOT_ALLOWED");
    }
    assertThat(statuses(activate(boss, batch, true, fill))).containsExactly("ACTIVATED");
    List<String> back = List.of(undoItem(other, propertyVersion(other)));
    assertThat(activationPage(member, batch, 0).get("items").get(0).get("undoable").booleanValue())
        .isFalse();
    assertThat(activationPage(boss, batch, 0).get("items").get(0).get("undoable").booleanValue())
        .isTrue();
    assertThat(statuses(undo(member, batch, true, back))).containsExactly("EDIT_NOT_ALLOWED");
    assertThat(statuses(undo(boss, batch, true, back))).containsExactly("RESTORED");

    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'PROPERTY', ?, ?, ?, now())",
        owner.office().getId(),
        shared,
        uploader.membership().getId(),
        manager.membership().getId());
    assertThat(
            statuses(
                activate(
                    member,
                    batch,
                    true,
                    List.of(fillItem(shared, propertyVersion(shared), "가상로 2", null)))))
        .containsExactly("ACTIVATED");
    assertThat(
            statuses(undo(member, batch, true, List.of(undoItem(shared, propertyVersion(shared))))))
        .containsExactly("RESTORED");
  }

  @Test
  void 중개보조원은_본인이_올렸고_담당자가_없는_초안만_활성화한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie deputy = importingDeputy(owner);
    Cookie colleague = importingDeputy(owner);
    long mine = readyPropertyBatch(deputy, "D-1,담당없음,,,,,,", "D-2,담당있음,,,,,,");
    executeBatch(deputy, mine);
    long ranByOwner = readyPropertyBatch(deputy, "D-3,대표가저장,,,,,,");
    executeBatch(boss, ranByOwner);
    long others = readyPropertyBatch(colleague, "D-4,동료가올림,,,,,,");
    executeBatch(colleague, others);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = NULL WHERE office_id = ?",
        owner.office().getId());
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE name = '담당있음'",
        agent.membership().getId());
    long open = propertyNamed("담당없음");
    long assigned = propertyNamed("담당있음");
    long saved = propertyNamed("대표가저장");
    long foreign = propertyNamed("동료가올림");

    for (boolean confirm : new boolean[] {false, true}) {
      for (long[] denied : new long[][] {{mine, assigned}, {ranByOwner, saved}}) {
        JsonNode result = activate(deputy, denied[0], confirm, List.of(fill(denied[1])));
        assertThat(statuses(result)).containsExactly("MANAGER_UNAVAILABLE");
        assertThat(result.get("items").get(0).get("reason").asString())
            .isEqualTo("EDIT_NOT_ALLOWED");
      }
      assertThat(statuses(activate(deputy, others, confirm, List.of(fill(foreign)))))
          .containsExactly("RESOURCE_NOT_FOUND");
      assertThat(statuses(activate(deputy, mine, confirm, List.of(fill(foreign)))))
          .containsExactly("RESOURCE_NOT_FOUND");
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE registration_stage = 'DRAFT'"
                    + " AND address IS NULL",
                Long.class))
        .isEqualTo(4);

    assertThat(statuses(activate(deputy, mine, true, List.of(fill(open)))))
        .containsExactly("ACTIVATED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT managing_membership_id FROM property WHERE id = ?", Long.class, open))
        .isEqualTo(owner.membership().getId());
    List<String> back = List.of(undoItem(open, propertyVersion(open)));
    assertThat(statuses(undo(deputy, mine, true, back))).containsExactly("EDIT_NOT_ALLOWED");
    assertThat(statuses(undo(boss, mine, true, back))).containsExactly("RESTORED");
  }

  private String fill(long property) {
    return fillItem(property, propertyVersion(property), "가상로 " + property, null);
  }

  private long propertyNamed(String name) {
    return jdbcTemplate.queryForObject("SELECT id FROM property WHERE name = ?", Long.class, name);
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
  void 일부만_활성화하고_가져오기를_취소해도_남은_매물은_되돌릴_수_있다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyPropertyBatch(cookie, "N-1,남을매물,,,,,,", "N-2,지울매물,,,,,,");
    executeBatch(cookie, batch);
    JsonNode item = activationPage(cookie, batch, 0).get("items").get(0);
    long id = item.get("propertyId").longValue();
    String fill = fillItem(id, item.get("version").longValue(), "가상로 3", null);
    activate(cookie, batch, true, List.of(fill));
    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batch + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelledCount").value(1));
    assertThat(batchStatus(batch)).isEqualTo("CANCELLED");

    JsonNode left = activationPage(cookie, batch, 0);
    assertThat(left.get("items")).hasSize(1);
    assertThat(left.get("items").get(0).get("undoable").booleanValue()).isTrue();
    assertThat(statuses(undo(cookie, batch, true, List.of(undoItem(id, propertyVersion(id))))))
        .containsExactly("RESTORED");
    assertError(
        mockMvc.perform(
            jsonPostAs(
                activationUrl(batch),
                body(true, List.of(fillItem(id, propertyVersion(id), "가상로 4", null))),
                cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT registration_stage || ':' || (address IS NULL) FROM property",
                String.class))
        .isEqualTo("DRAFT:true");
  }

  @Test
  void 권한이_없는_직원에게는_묶음이_있는지와_끝났는지를_구분해_알려_주지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var uploader = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var colleague = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(uploader);
    long unfinished = readyPropertyBatch(member, "W-1,끝나지않음,,,,,,");
    long missing = unfinished + 1_000;
    String body = body(false, List.of(fillItem(1, 1, "가상로 5", null)));

    for (long batch : new long[] {unfinished, missing}) {
      assertThat(statuses(send(activationUrl(batch), cookieOf(colleague), body)))
          .containsExactly("RESOURCE_NOT_FOUND");
    }
    assertError(
        mockMvc.perform(jsonPostAs(activationUrl(unfinished), body, member)),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + uploader.membership().getId(),
                "{\"allowed\":false}",
                cookieOf(owner),
                null))
        .andExpect(status().isOk());
    for (long batch : new long[] {unfinished, missing}) {
      assertError(
          mockMvc.perform(jsonPostAs(activationUrl(batch), body, member)), ErrorCode.FORBIDDEN);
    }
  }

  @Test
  void 목록의_되돌리기_표시는_연결된_매물을_빼고_빈칸_주소는_원래_값으로_되돌린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = readyPropertyBatch(cookie, "B-1,빈칸주소,,,,,,", "B-2,관심연결,,,,,,", "B-3,업무연결,,,,,,");
    executeBatch(cookie, batch);
    jdbcTemplate.update("UPDATE property SET address = '  ' WHERE name = '빈칸주소'");
    List<String> fills = new ArrayList<>();
    List<Long> ids = new ArrayList<>();
    for (JsonNode item : activationPage(cookie, batch, 0).get("items")) {
      long id = item.get("propertyId").longValue();
      ids.add(id);
      fills.add(fillItem(id, item.get("version").longValue(), "가상로 " + id, null));
    }
    assertThat(statuses(activate(cookie, batch, true, fills))).containsOnly("ACTIVATED");
    long customer = createCustomer(cookie, "합성관심", null, owner.membership().getId());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/" + customer + "/property-interests",
                "{\"propertyId\":" + ids.get(1) + ",\"startDate\":\"2026-09-05\"}",
                cookie))
        .andExpect(status().isCreated());

    connectTask(owner, cookie, ids.get(2));

    JsonNode items = activationPage(cookie, batch, 0).get("items");
    assertThat(items.get(0).get("undoable").booleanValue()).isTrue();
    assertThat(items.get(1).get("undoable").booleanValue()).isFalse();
    assertThat(items.get(2).get("undoable").booleanValue()).isFalse();
    long worked = ids.get(2);
    for (boolean confirm : new boolean[] {false, true}) {
      assertThat(
              statuses(
                  undo(cookie, batch, confirm, List.of(undoItem(worked, propertyVersion(worked))))))
          .containsExactly("IN_USE");
    }
    long blank = ids.getFirst();
    assertThat(
            statuses(undo(cookie, batch, true, List.of(undoItem(blank, propertyVersion(blank))))))
        .containsExactly("RESTORED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT address FROM property WHERE id = ?", String.class, blank))
        .isEqualTo("  ");
  }

  private void connectTask(TestData.Staff owner, Cookie cookie, long property) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/tasks",
                "{\"title\":\"합성 업무\",\"dueDate\":\"2027-02-01\",\"assigneeMembershipId\":"
                    + owner.membership().getId()
                    + ",\"relatedPropertyId\":"
                    + property
                    + "}",
                cookie))
        .andExpect(status().isCreated());
  }

  @Test
  void 업무를_연결한_초안은_지우지_않고_보관한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    executeBatch(cookie, readyPropertyBatch(cookie, "T-1,업무초안,,,,,,", "T-2,그냥초안,,,,,,"));
    long worked = propertyNamed("업무초안");
    connectTask(owner, cookie, worked);

    for (long id : new long[] {worked, propertyNamed("그냥초안")}) {
      mockMvc.perform(deleteAs("/api/properties/" + id, cookie)).andExpect(status().isNoContent());
    }

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT name FROM property WHERE deleted_at IS NOT NULL", String.class))
        .containsExactly("업무초안");
    assertThat(count("property")).isEqualTo(1);
  }

  private static String undoItem(long id, long version) {
    return "{\"propertyId\":" + id + ",\"version\":" + version + "}";
  }

  private static String fillItem(long id, long version, String address, String reason) {
    return "{\"propertyId\":"
        + id
        + ",\"version\":"
        + version
        + ",\"address\":\""
        + address
        + "\""
        + (reason == null ? "" : ",\"duplicateOverrideReason\":\"" + reason + "\"")
        + "}";
  }

  private static String body(boolean confirm, List<String> items) {
    return "{\"confirm\":" + confirm + ",\"items\":[" + String.join(",", items) + "]}";
  }

  private JsonNode activate(Cookie cookie, long batch, boolean confirm, List<String> items)
      throws Exception {
    return send(activationUrl(batch), cookie, body(confirm, items));
  }

  private JsonNode undo(Cookie cookie, long batch, boolean confirm, List<String> items)
      throws Exception {
    return send(activationUrl(batch) + "/undo", cookie, body(confirm, items));
  }

  private JsonNode send(String url, Cookie cookie, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(jsonPostAs(url, body, cookie)).andExpect(status().isOk()).andReturn());
  }

  private JsonNode activationPage(Cookie cookie, long batch, int page) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet(activationUrl(batch) + "?page=" + page, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private static List<String> statuses(JsonNode result) {
    List<String> statuses = new ArrayList<>();
    result.get("items").forEach(item -> statuses.add(item.get("status").asString()));
    return statuses;
  }

  private List<String> editedFields(long office) {
    return jdbcTemplate.queryForList(
        "SELECT array_to_string(changed_fields, ',') FROM work_edit_event"
            + " WHERE office_id = ? AND target_type = 'PROPERTY' ORDER BY id",
        String.class,
        office);
  }

  @Test
  void 다른_사무소의_담당자는_저장하지_않고_기본값으로_덮어쓰지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var foreign = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = readyPropertyBatch(cookie, "P-3,선택확인,시험로 12,,,,,");
    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-batches/"
                    + batch
                    + "/execute?managingMembershipId="
                    + foreign.membership().getId(),
                "",
                cookie))
        .andExpect(status().isOk());
    String url = activationUrl(batch);
    JsonNode row =
        AuthFlowSupport.json(
                mockMvc
                    .perform(authedGet(url, cookie))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].reason").value("READY"))
                    .andExpect(jsonPath("$.items[0].managingMembershipId").doesNotExist())
                    .andReturn())
            .get("items")
            .get(0);
    long id = row.get("propertyId").longValue();
    String preview =
        """
        {"confirm":false,"items":[{"propertyId":%d,"version":%d}]}
        """
            .formatted(id, row.get("version").longValue());
    mockMvc
        .perform(jsonPostAs(url, preview, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("READY"));
    String apply =
        """
        {"confirm":true,"items":[{"propertyId":%d,"version":%d}]}
        """
            .formatted(id, row.get("version").longValue());
    jdbcTemplate.update("UPDATE property SET version = version + 1 WHERE id = ?", id);
    mockMvc
        .perform(jsonPostAs(url, apply, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("VERSION_CONFLICT"));
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.draftCount").value(1));
  }

  private String activationUrl(long batch) {
    return "/api/import-batches/" + batch + "/property-activation";
  }
}
