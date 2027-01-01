package com.sairo.be.global.security.scope;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class RecordScopeIntegrationTest extends VisitIntegrationTestBase {

  private static final String HIDDEN_CUSTOMER = "권한 없는 고객";
  private static final String HIDDEN_PROPERTY = "권한 없는 매물";

  private TestData.Staff owner;
  private TestData.Staff mine;
  private TestData.Staff other;
  private Cookie ownerCookie;
  private Cookie cookie;
  private long office;
  private long me;
  private long them;
  private long myCustomer;
  private long theirCustomer;
  private long myProperty;
  private long theirProperty;

  @BeforeEach
  void setUp() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    mine = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    ownerCookie = cookieOf(owner);
    cookie = cookieOf(mine);
    office = owner.office().getId();
    me = mine.membership().getId();
    them = other.membership().getId();
    myCustomer = createCustomer(ownerCookie, "가람 고객", "010-1111-1111", me);
    theirCustomer = createCustomer(ownerCookie, "나루 고객", "010-2222-2222", them);
    myProperty = property("가람 매물", me);
    theirProperty = property("나루 매물", them);
  }

  private long property(String name, long manager) throws Exception {
    long id = createProperty(ownerCookie, name, categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ?, address = ? WHERE id = ?",
        manager,
        "시험로 " + name,
        id);
    return id;
  }

  private void narrow() {
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        office,
        owner.membership().getId());
  }

  private void share(String type, long id, boolean canEdit) {
    jdbcTemplate.update("DELETE FROM work_share WHERE target_type = ? AND target_id = ?", type, id);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at, can_edit) VALUES (?, ?, ?, ?, ?, now(), ?)",
        office,
        type,
        id,
        me,
        them,
        canEdit);
  }

  private JsonNode ok(RequestBuilder request) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private String body(RequestBuilder request) throws Exception {
    return ok(request).toString();
  }

  private void notFound(RequestBuilder request) throws Exception {
    assertError(mockMvc.perform(request), ErrorCode.RESOURCE_NOT_FOUND);
  }

  private void restricted(RequestBuilder request) throws Exception {
    assertError(mockMvc.perform(request), ErrorCode.RECORD_SCOPE_RESTRICTED);
  }

  private static List<Long> ids(JsonNode page, String key) {
    return page.get("items").valueStream().map(item -> item.get(key).longValue()).toList();
  }

  private long task(String title, long assignee, Long customer, Long property) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, status, due_date,"
                + " related_customer_id, related_property_id, source_type)"
                + " VALUES (?, ?, ?, 'TODO', ?, ?, ?, 'MANUAL') RETURNING id",
            Long.class,
            office,
            title,
            assignee,
            java.sql.Date.valueOf(today()),
            customer,
            property);
    return id == null ? -1 : id;
  }

  @Test
  void 설정이_없으면_직원은_지금처럼_사무소_기록을_모두_쓴다() throws Exception {
    ok(authedGet("/api/customers/" + theirCustomer, cookie));
    ok(authedGet("/api/properties/" + theirProperty, cookie));
    assertThat(ids(ok(authedGet("/api/customers", cookie)), "customerId"))
        .containsExactlyInAnyOrder(myCustomer, theirCustomer);
    assertThat(ids(ok(authedGet("/api/properties", cookie)), "propertyId"))
        .containsExactlyInAnyOrder(myProperty, theirProperty);
    JsonNode check =
        ok(authedGet("/api/customers/duplicate-candidates?name=나루 고객&phone=01022222222", cookie));
    assertThat(check.get("items")).hasSize(1);
    assertThat(check.has("otherManagerOverlap")).isFalse();
    assertThat(check.has("overlapMessage")).isFalse();
  }

  @Test
  void ALL로_저장한_사무소도_좁히지_않은_것과_같다() throws Exception {
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, changed_by_membership_id, changed_at)"
            + " VALUES (?, ?, now())",
        office,
        owner.membership().getId());

    ok(authedGet("/api/customers/" + theirCustomer, cookie));
    ok(authedGet("/api/settlements", cookie));
  }

  @Test
  void 범위를_좁히면_남의_고객과_매물은_없는_번호와_같게_답한다() throws Exception {
    long consultation = createConsultationRow(theirCustomer, them, "FOLLOWUP");
    narrow();

    ok(authedGet("/api/customers/" + myCustomer, cookie));
    ok(authedGet("/api/properties/" + myProperty, cookie));
    for (String path : List.of("", "/consultations", "/inquiries", "/contact-hours", "/timeline")) {
      notFound(authedGet("/api/customers/" + theirCustomer + path, cookie));
      notFound(authedGet("/api/customers/999999999" + path, cookie));
    }
    for (String path : List.of("", "/offers", "/access-approvals")) {
      notFound(authedGet("/api/properties/" + theirProperty + path, cookie));
    }
    notFound(authedGet("/api/customer-consultations/" + consultation + "/revisions", cookie));
    notFound(
        jsonPatchAs(
            "/api/customers/" + theirCustomer,
            "{\"name\":\"바꿈\"}",
            cookie,
            customerVersion(theirCustomer)));
    notFound(
        jsonPatchAs(
            "/api/properties/" + theirProperty,
            "{\"name\":\"바꿈\"}",
            cookie,
            propertyVersion(theirProperty)));
    notFound(deleteAs("/api/customers/" + theirCustomer, cookie));
    ok(authedGet("/api/customers/" + theirCustomer, ownerCookie));
    ok(authedGet("/api/properties/" + theirProperty, ownerCookie));
  }

  @Test
  void 공유받은_기록은_보기만_되고_수정은_따로_준_경우만_된다() throws Exception {
    narrow();
    share("CUSTOMER", theirCustomer, false);
    share("PROPERTY", theirProperty, false);

    ok(authedGet("/api/customers/" + theirCustomer, cookie));
    ok(authedGet("/api/properties/" + theirProperty, cookie));
    notFound(rename(theirCustomer));

    share("CUSTOMER", theirCustomer, true);
    ok(rename(theirCustomer));
    restricted(
        jsonPatchAs(
            "/api/customers/" + theirCustomer,
            "{\"managingMembershipId\":" + me + "}",
            cookie,
            customerVersion(theirCustomer)));
    notFound(deleteAs("/api/customers/" + theirCustomer, cookie));

    jdbcTemplate.update("DELETE FROM work_share WHERE target_id = ?", theirCustomer);
    notFound(authedGet("/api/customers/" + theirCustomer, cookie));
  }

  private RequestBuilder rename(long customer) {
    return jsonPatchAs(
        "/api/customers/" + customer, "{\"name\":\"고친 이름\"}", cookie, customerVersion(customer));
  }

  @Test
  void 목록과_검색과_건수는_내_범위만_센다() throws Exception {
    long shared = createCustomer(ownerCookie, "다솜 고객", "010-3333-3333", them);
    share("CUSTOMER", shared, false);
    narrow();

    JsonNode customers = ok(authedGet("/api/customers", cookie));
    assertThat(ids(customers, "customerId")).containsExactlyInAnyOrder(myCustomer, shared);
    assertThat(customers.get("totalElements").longValue()).isEqualTo(2);
    assertThat(ids(ok(authedGet("/api/customers?keyword=고객", cookie)), "customerId"))
        .containsExactlyInAnyOrder(myCustomer, shared);
    assertThat(ids(ok(authedGet("/api/customers?keyword=나루", cookie)), "customerId")).isEmpty();
    assertThat(ids(ok(authedGet("/api/customers?keyword=2222", cookie)), "customerId")).isEmpty();
    assertThat(ids(ok(authedGet("/api/customers?role=OTHER", cookie)), "customerId"))
        .containsExactlyInAnyOrder(myCustomer, shared);
    assertThat(
            ids(ok(jsonPostAs("/api/customers/slice", "{\"criteria\":{}}", cookie)), "customerId"))
        .containsExactlyInAnyOrder(myCustomer, shared);
    assertThat(
            ids(ok(jsonPostAs("/api/customers/filter", "{\"criteria\":{}}", cookie)), "customerId"))
        .containsExactlyInAnyOrder(myCustomer, shared);
    assertThat(
            ok(jsonPostAs("/api/customers/count", "{\"criteria\":{}}", cookie))
                .get("totalElements")
                .longValue())
        .isEqualTo(2);
    assertThat(ids(ok(authedGet("/api/work/customers", cookie)), "customerId"))
        .containsExactlyInAnyOrder(myCustomer, shared);

    assertThat(ids(ok(authedGet("/api/properties", cookie)), "propertyId"))
        .containsExactly(myProperty);
    assertThat(ids(ok(authedGet("/api/properties?keyword=매물", cookie)), "propertyId"))
        .containsExactly(myProperty);
    assertThat(ids(ok(authedGet("/api/properties?keyword=나루", cookie)), "propertyId")).isEmpty();
    insertOffer(myProperty, "SALE", "NEGOTIATING", 500_000_000L, null, null);
    insertOffer(theirProperty, "SALE", "NEGOTIATING", 500_000_000L, null, null);
    assertThat(ids(ok(authedGet("/api/properties?dealStatus=NEGOTIATING", cookie)), "propertyId"))
        .containsExactly(myProperty);
    assertThat(ids(ok(authedGet("/api/properties?dealStatus=AVAILABLE", cookie)), "propertyId"))
        .isEmpty();
    assertThat(
            ids(ok(jsonPostAs("/api/properties/slice", "{\"criteria\":{}}", cookie)), "propertyId"))
        .containsExactly(myProperty);

    assertThat(ids(ok(authedGet("/api/customers", ownerCookie)), "customerId")).hasSize(3);
  }

  @Test
  void 내_매물에_걸린_남의_고객은_이름과_번호를_가리고_이름으로_찾을_수도_없다() throws Exception {
    linkOwnerOccupant(office, myProperty, theirCustomer, "OWNER", "2026-01-01");
    narrow();

    assertThat(body(authedGet("/api/properties/" + myProperty, cookie)))
        .contains(HIDDEN_CUSTOMER)
        .doesNotContain("나루", "2222");
    assertThat(body(authedGet("/api/properties", cookie)))
        .contains(HIDDEN_CUSTOMER)
        .doesNotContain("나루");
    assertThat(ids(ok(authedGet("/api/properties?keyword=나루", cookie)), "propertyId")).isEmpty();
    assertThat(body(authedGet("/api/properties/" + myProperty, ownerCookie))).contains("나루 고객");
  }

  @Test
  void 내_고객에_걸린_남의_매물은_이름을_가린다() throws Exception {
    linkOwnerOccupant(office, theirProperty, myCustomer, "OWNER", "2026-01-01");
    narrow();

    assertThat(body(authedGet("/api/customers/" + myCustomer, cookie)))
        .contains(HIDDEN_PROPERTY)
        .doesNotContain("나루");
    assertThat(body(authedGet("/api/customers/" + myCustomer, ownerCookie))).contains("나루 매물");
  }

  @Test
  void 본문으로_남의_기록을_연결할_수_없다() throws Exception {
    narrow();

    notFound(
        jsonPostAs(
            "/api/properties/" + myProperty + "/owner-occupants",
            "{\"customerId\":"
                + theirCustomer
                + ",\"role\":\"OWNER\",\"startDate\":\"2026-01-01\"}",
            cookie));
    notFound(
        jsonPostAs(
            "/api/customers/" + myCustomer + "/property-interests",
            "{\"propertyId\":" + theirProperty + "}",
            cookie));
    notFound(
        jsonPostAs(
            "/api/tasks",
            "{\"title\":\"할 일\",\"relatedCustomerId\":" + theirCustomer + "}",
            cookie));
    notFound(
        jsonPostAs(
            "/api/home/recent",
            "{\"targetType\":\"CUSTOMER\",\"targetId\":" + theirCustomer + "}",
            cookie));
    notFound(
        jsonPostAs(
            "/api/visit-coordinations",
            "{\"customerId\":"
                + myCustomer
                + ",\"candidatePropertyIds\":["
                + theirProperty
                + "],\"periodStartDate\":\""
                + today()
                + "\",\"periodEndDate\":\""
                + today().plusDays(2)
                + "\"}",
            cookie));
  }

  @Test
  void 중복_확인은_남의_기록과_겹쳤다는_것만_알리고_횟수를_제한한다() throws Exception {
    narrow();

    JsonNode customer =
        ok(authedGet("/api/customers/duplicate-candidates?name=나루 고객&phone=01022222222", cookie));
    assertThat(customer.get("items")).isEmpty();
    assertThat(customer.get("otherManagerOverlap").booleanValue()).isTrue();
    assertThat(customer.get("overlapMessage").asString()).isEqualTo(RecordScope.OVERLAP_MESSAGE);
    assertThat(customer.toString()).doesNotContain("나루", "2222", String.valueOf(theirCustomer));

    JsonNode property = ok(authedGet("/api/properties/duplicate-check?address=시험로 나루 매물", cookie));
    assertThat(property.get("matches")).isEmpty();
    assertThat(property.get("otherManagerOverlap").booleanValue()).isTrue();

    JsonNode none =
        ok(authedGet("/api/customers/duplicate-candidates?name=없음&phone=01099990000", cookie));
    assertThat(none.get("otherManagerOverlap").booleanValue()).isFalse();
    assertThat(none.has("overlapMessage")).isFalse();

    String overlapping =
        "{\"name\":\"새 매물\",\"categoryId\":"
            + categoryIdOf("APARTMENT")
            + ",\"address\":\"시험로 나루 매물\"}";
    JsonNode refused =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/properties", overlapping, cookie))
                .andExpect(status().isBadRequest())
                .andReturn());
    assertThat(refused.toString()).doesNotContain("나루");

    for (int i = 0; i < 56; i++) {
      ok(authedGet("/api/customers/duplicate-candidates?name=없음&phone=01099990000", cookie));
    }
    assertError(
        mockMvc.perform(
            authedGet("/api/customers/duplicate-candidates?name=없음&phone=01099990000", cookie)),
        ErrorCode.RATE_LIMITED);
    assertError(
        mockMvc.perform(jsonPostAs("/api/properties", overlapping, cookie)),
        ErrorCode.RATE_LIMITED);
  }

  @Test
  void 홈과_달력과_업무는_본인_것만_보이고_남의_이름은_가린다() throws Exception {
    long ownTask = task("내 업무", me, theirCustomer, theirProperty);
    long theirTask = task("남의 업무", them, theirCustomer, theirProperty);
    long sharedTask = task("같이 보는 업무", them, null, null);
    share("TASK", sharedTask, false);
    narrow();

    JsonNode tasks = ok(authedGet("/api/tasks", cookie));
    assertThat(ids(tasks, "taskId")).containsExactlyInAnyOrder(ownTask, sharedTask);
    assertThat(tasks.toString())
        .contains(HIDDEN_CUSTOMER)
        .doesNotContain("남의 업무", "나루 고객", "나루 매물");
    ok(authedGet("/api/tasks/" + sharedTask, cookie));
    assertThat(body(authedGet("/api/tasks/" + ownTask, cookie)))
        .contains(HIDDEN_CUSTOMER)
        .doesNotContain("나루");
    notFound(authedGet("/api/tasks/" + theirTask, cookie));
    assertThat(body(jsonPostAs("/api/tasks/slice", "{\"criteria\":{}}", cookie)))
        .doesNotContain("남의 업무", "나루 고객");
    for (String path :
        List.of(
            "/api/home",
            "/api/home/overview",
            "/api/home/calendar?date=" + today(),
            "/api/calendar/items?from=" + today() + "&to=" + today().plusDays(1),
            "/api/calendar/items?from="
                + today()
                + "&to="
                + today().plusDays(1)
                + "&memberId="
                + them)) {
      assertThat(body(authedGet(path, cookie))).as(path).doesNotContain("남의 업무", "나루 고객", "나루 매물");
    }
    ok(authedGet("/api/calendar/days?from=" + today() + "&to=" + today().plusDays(1), cookie));
    assertThat(body(authedGet("/api/tasks", ownerCookie))).contains("남의 업무", "나루 고객");
  }

  private long contract(long property, long manager) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/properties/" + property + "/contracts",
                        "{\"dealType\":\"SALE\",\"managingMembershipId\":"
                            + manager
                            + ",\"signedDate\":\""
                            + today()
                            + "\",\"salePrice\":500000000,"
                            + "\"balanceDueDatePendingReason\":\"잔금일 협의 중\","
                            + "\"sellerLandlordParties\":[{\"name\":\"박매도\"}],"
                            + "\"buyerTenantParties\":[{\"name\":\"정매수\"}]}",
                        ownerCookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("contractId")
        .longValue();
  }

  @Test
  void 계약은_담당자만_보고_남의_매물_주소는_가린다() throws Exception {
    long ownContract = contract(theirProperty, me);
    long theirContract = contract(myProperty, them);
    narrow();

    JsonNode contracts = ok(authedGet("/api/contracts", cookie));
    assertThat(ids(contracts, "contractId")).containsExactly(ownContract);
    assertThat(contracts.toString()).contains(HIDDEN_PROPERTY).doesNotContain("나루");
    assertThat(ids(ok(authedGet("/api/contracts?propertyAddress=나루", cookie)), "contractId"))
        .isEmpty();
    assertThat(body(authedGet("/api/contracts/" + ownContract, cookie)))
        .contains("박매도")
        .doesNotContain("나루");
    for (String path :
        List.of("", "/revisions", "/status-history", "/fees", "/payment-schedules")) {
      notFound(authedGet("/api/contracts/" + theirContract + path, cookie));
    }
    assertThat(
            body(
                authedGet(
                    "/api/calendar/items?from=" + today() + "&to=" + today().plusDays(1), cookie)))
        .contains(HIDDEN_PROPERTY)
        .doesNotContain("나루");
    assertThat(ids(ok(authedGet("/api/contracts", ownerCookie)), "contractId")).hasSize(2);
  }

  @Test
  void 담당자가_없는_매물의_이름과_주소도_가린다() throws Exception {
    long unassigned = property("다솜 매물", them);
    long own = contract(unassigned, me);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = NULL WHERE id = ?", unassigned);
    narrow();

    notFound(authedGet("/api/properties/" + unassigned, cookie));
    for (String path :
        List.of(
            "/api/contracts",
            "/api/contracts/" + own,
            "/api/calendar/items?from=" + today() + "&to=" + today().plusDays(1))) {
      assertThat(body(authedGet(path, cookie))).as(path).doesNotContain("다솜");
    }
    assertThat(body(authedGet("/api/contracts", cookie))).contains(HIDDEN_PROPERTY);
    assertThat(body(authedGet("/api/contracts", ownerCookie))).contains("다솜");
  }

  @Test
  void 방문_조율은_담당자만_보고_남의_고객과_매물_이름은_가린다() throws Exception {
    long hiddenProperty = newProperty(ownerCookie);
    long own =
        createCoordination(
                ownerCookie, theirCustomer, me, today(), today().plusDays(3), hiddenProperty)
            .get("coordinationId")
            .longValue();
    long theirs =
        createCoordination(
                ownerCookie, myCustomer, them, today(), today().plusDays(3), hiddenProperty)
            .get("coordinationId")
            .longValue();
    narrow();

    JsonNode visits = ok(authedGet("/api/visit-coordinations", cookie));
    assertThat(ids(visits, "coordinationId")).containsExactly(own);
    assertThat(visits.toString()).contains(HIDDEN_CUSTOMER).doesNotContain("나루", "후보 매물");
    assertThat(body(authedGet("/api/visit-coordinations/" + own, cookie)))
        .contains(HIDDEN_CUSTOMER)
        .doesNotContain("나루", "후보 매물");
    notFound(authedGet("/api/visit-coordinations/" + theirs, cookie));
    notFound(authedGet("/api/visit-coordinations/" + theirs + "/contact-records", cookie));
    restricted(authedGet("/api/visit-coordinations/" + own + "/confirmation-messages", cookie));
    ok(authedGet("/api/visit-coordinations/" + theirs, ownerCookie));
  }

  @Test
  void 사무소_합계와_정산과_내보내기와_이전은_막고_대표는_그대로_쓴다() throws Exception {
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    narrow();

    for (String path : List.of("/api/settlements", "/api/exports", "/api/import-batches")) {
      restricted(authedGet(path, cookie));
    }
    restricted(authedGet("/api/import-batches", cookieOf(deputy)));
    restricted(jsonPostAs("/api/customers/count-jobs", "{\"criteria\":{}}", cookie));
    restricted(jsonPostAs("/api/properties/count-jobs", "{\"criteria\":{}}", cookie));
    restricted(jsonPostAs("/api/exports", "{}", cookie));
    restricted(jsonPostAs("/api/field-search", "{}", cookie));
    restricted(jsonPostAs("/api/property-buildings/slice", "{}", cookie));
    restricted(authedGet("/api/properties/" + myProperty + "/matching-customers", cookie));
    restricted(authedGet("/api/bulk-jobs", cookie));
    restricted(authedGet("/api/import-sessions", cookie));
    ok(authedGet("/api/settlements", ownerCookie));
  }

  private static String shares(String expected, String desired, String editable) {
    return "{\"expectedMembershipIds\":["
        + expected
        + "],\"membershipIds\":["
        + desired
        + "]"
        + (editable == null ? "" : ",\"editableMembershipIds\":[" + editable + "]")
        + "}";
  }

  @Test
  void 공유할_때_수정_권한을_따로_주고_생략하면_그대로_둔다() throws Exception {
    String url = "/api/work/shares/CUSTOMER/" + theirCustomer;

    JsonNode first = ok(jsonPutAs(url, shares("", "" + me, null), ownerCookie, null));
    assertThat(first.get("editableMembershipIds")).isEmpty();
    JsonNode granted = ok(jsonPutAs(url, shares("" + me, "" + me, "" + me), ownerCookie, null));
    assertThat(granted.get("editableMembershipIds").get(0).longValue()).isEqualTo(me);
    JsonNode kept = ok(jsonPutAs(url, shares("" + me, "" + me, null), ownerCookie, null));
    assertThat(kept.get("editableMembershipIds")).hasSize(1);
    mockMvc
        .perform(
            authedGet("/api/work/lookup?targetType=CUSTOMER&ids=" + theirCustomer, ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].sharedMembers[0].canEdit").value(true));
    JsonNode revoked = ok(jsonPutAs(url, shares("" + me, "" + me, ""), ownerCookie, null));
    assertThat(revoked.get("editableMembershipIds")).isEmpty();
    assertError(
        mockMvc.perform(jsonPutAs(url, shares("" + me, "", "" + me), ownerCookie, null)),
        ErrorCode.INVALID_REQUEST);

    narrow();
    notFound(jsonPutAs(url, shares("" + me, "", null), cookie, null));
    assertThat(
            ok(authedGet("/api/work/lookup?targetType=PROPERTY&ids=" + theirProperty, cookie))
                .get("items"))
        .isEmpty();
  }

  @Test
  void 병합된_고객은_마지막_고객의_담당자를_따른다() throws Exception {
    long merged = createCustomer(ownerCookie, "라온 고객", "010-4444-4444", me);
    mergeRow(theirCustomer, merged, owner.membership().getId());
    narrow();

    notFound(authedGet("/api/customers/" + merged, cookie));
    assertThat(ids(ok(authedGet("/api/customers", cookie)), "customerId"))
        .containsExactly(myCustomer);

    jdbcTemplate.update(
        "UPDATE customer SET managing_membership_id = ? WHERE id = ?", me, theirCustomer);
    assertThat(ids(ok(authedGet("/api/customers?keyword=라온", cookie)), "customerId"))
        .containsExactly(theirCustomer);
  }

  @Test
  void 빠른_저장은_남의_고객과_번호가_같다는_것만_알린다() throws Exception {
    mockMvc
        .perform(
            jsonPutAs(
                "/api/quick-records/customer-defaults",
                "{\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
                    + "\"dataPurpose\":\"매물 상담\",\"retentionMonths\":12}",
                ownerCookie,
                null))
        .andExpect(status().isOk());
    narrow();

    JsonNode saved =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/quick-records/customers", "{\"phone\":\"01022222222\"}", cookie))
                .andExpect(status().isCreated())
                .andReturn());

    assertThat(saved.get("samePhoneCustomers")).isEmpty();
    assertThat(saved.get("otherManagerOverlap").booleanValue()).isTrue();
    assertThat(saved.toString()).doesNotContain("나루");
  }

  private long namedContract(long property, long manager, long seller, String name) {
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, managing_membership_id, deal_type,"
                + " contract_status, sale_price, signed_date, seller_landlord_name,"
                + " seller_landlord_phone, buyer_tenant_name) VALUES (?, ?, ?, 'SALE', 'DRAFT',"
                + " 500000000, ?, ?, '010-7777-7777', '정매수') RETURNING id",
            Long.class,
            office,
            property,
            manager,
            java.sql.Date.valueOf(today()),
            name);
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, phone, customer_id)"
            + " VALUES (?, 'SELLER_LANDLORD', 1, ?, '010-7777-7777', ?), (?, 'BUYER_TENANT', 1,"
            + " '정매수', '010-8888-8888', NULL)",
        id,
        name,
        seller,
        id);
    return id;
  }

  @Test
  void 볼_수_없는_계약의_당사자_이름은_보이는_매물과_고객을_거쳐도_나오지_않는다() throws Exception {
    long hidden = namedContract(myProperty, them, myCustomer, "박매도");
    jdbcTemplate.update(
        "INSERT INTO contract_status_history (contract_id, track, to_status, effective_at,"
            + " changed_by_membership_id) VALUES (?, 'CONTRACT', 'DRAFT', now(), ?)",
        hidden,
        them);
    task("계약 확인", me, myCustomer, myProperty);
    assertThat(ok(authedGet("/api/properties/" + myProperty, cookie)).get("contracts")).hasSize(1);
    assertThat(body(authedGet("/api/customers/" + myCustomer + "/timeline", cookie)))
        .contains("CONTRACT_STATUS");
    narrow();

    String range = "from=" + today() + "&to=" + today().plusDays(1);
    for (String path :
        List.of(
            "/api/properties",
            "/api/properties/" + myProperty,
            "/api/properties/" + myProperty + "/offers",
            "/api/customers",
            "/api/customers/" + myCustomer,
            "/api/customers/" + myCustomer + "/timeline",
            "/api/customers/" + myCustomer + "/inquiries",
            "/api/contracts",
            "/api/contracts?partyName=박매도",
            "/api/tasks",
            "/api/home",
            "/api/home/overview",
            "/api/home/calendar?date=" + today(),
            "/api/calendar/items?" + range,
            "/api/calendar/days?" + range,
            "/api/notifications",
            "/api/visit-coordinations",
            "/api/quick-records")) {
      assertThat(body(authedGet(path, cookie)))
          .as(path)
          .doesNotContain(
              "박매도", "정매수", "010-7777", "010-8888", "\"contractId\":" + hidden, "CONTRACT_STATUS");
    }
    assertThat(
            body(
                jsonPostAs(
                    "/api/contracts/search", "{\"criteria\":{\"partyName\":\"박매도\"}}", cookie)))
        .doesNotContain("박매도", "정매수");
    for (String path :
        List.of(
            "",
            "/revisions",
            "/status-history",
            "/fees",
            "/payment-schedules",
            "/followup-tasks")) {
      notFound(authedGet("/api/contracts/" + hidden + path, cookie));
    }
    restricted(authedGet("/api/exports", cookie));
    restricted(authedGet("/api/settlements", cookie));
    assertThat(ok(authedGet("/api/properties/" + myProperty, ownerCookie)).get("contracts"))
        .hasSize(1);
  }

  @Test
  void 맡은_계약에서는_이름만_보이고_볼_수_없는_고객의_연락처는_가리되_저장해도_지워지지_않는다() throws Exception {
    long own = namedContract(myProperty, me, theirCustomer, "박매도");
    narrow();
    String path = "/api/contracts/" + own;

    JsonNode party = ok(authedGet(path, cookie)).get("sellerLandlordParties").get(0);
    assertThat(party.get("name").asString()).isEqualTo("박매도");
    assertThat(party.get("phone").isNull()).isTrue();
    assertThat(party.get("phoneHidden").booleanValue()).isTrue();
    JsonNode buyer = ok(authedGet(path, cookie)).get("buyerTenantParties").get(0);
    assertThat(buyer.get("phone").asString()).isEqualTo("010-8888-8888");
    assertThat(buyer.has("phoneHidden")).isFalse();
    assertThat(body(authedGet("/api/contracts?partyName=박매도", cookie)))
        .contains("박매도")
        .doesNotContain("010-7777");
    notFound(authedGet("/api/customers/" + theirCustomer, cookie));
    notFound(authedGet("/api/customers/" + theirCustomer + "/timeline", cookie));

    mockMvc
        .perform(
            jsonPatchAs(
                path + "/draft",
                "{\"sellerLandlordParties\":[{\"partyId\":"
                    + party.get("partyId").longValue()
                    + ",\"name\":\"박매도\",\"phone\":null,\"customerId\":"
                    + theirCustomer
                    + "}]}",
                cookie,
                1))
        .andExpect(status().isOk());
    JsonNode kept = ok(authedGet(path, ownerCookie)).get("sellerLandlordParties").get(0);
    assertThat(kept.get("phone").asString()).isEqualTo("010-7777-7777");
    assertThat(kept.has("phoneHidden")).isFalse();
  }

  @Test
  void 볼_수_없는_계약에서_생긴_업무는_원본_번호를_주지_않는다() throws Exception {
    long hidden = namedContract(myProperty, them, myCustomer, "박매도");
    long id = task("잔금 확인", me, null, myProperty);
    jdbcTemplate.update(
        "UPDATE task SET source_type = 'CONTRACT_BALANCE', source_id = ? WHERE id = ?", hidden, id);
    assertThat(ok(authedGet("/api/tasks/" + id, cookie)).get("sourceId").longValue())
        .isEqualTo(hidden);
    narrow();

    assertThat(ok(authedGet("/api/tasks/" + id, cookie)).get("sourceId").isNull()).isTrue();
    JsonNode today = ok(authedGet("/api/home/overview", cookie)).get("today").get("items").get(0);
    assertThat(today.get("sourceType").asString()).isEqualTo("CONTRACT_BALANCE");
    assertThat(today.get("sourceId").isNull()).isTrue();
  }
}
