package com.sairo.be.global.security.scope;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractExpiryNoticeService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.VisitWorkHooks;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Date;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class RecordScopeEnforcementIntegrationTest extends VisitIntegrationTestBase {

  private static final String HIDDEN_PROPERTY = "권한 없는 매물";

  @Autowired private ContractExpiryNoticeService expiryNoticeService;
  @Autowired private VisitWorkHooks visitWorkHooks;
  @Autowired private TransactionTemplate transactionTemplate;

  private TestData.Staff owner;
  private TestData.Staff mine;
  private Cookie ownerCookie;
  private Cookie cookie;
  private long office;
  private long me;
  private long them;
  private long myCustomer;

  @BeforeEach
  void setUp() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    mine = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    ownerCookie = cookieOf(owner);
    cookie = cookieOf(mine);
    office = owner.office().getId();
    me = mine.membership().getId();
    them = other.membership().getId();
    myCustomer = createCustomer(ownerCookie, "가람 고객", "010-1111-1111", me);
  }

  private long property(String name, long manager) throws Exception {
    long id = newProperty(ownerCookie);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ?, name = ? WHERE id = ?", manager, name, id);
    return id;
  }

  private void narrow() {
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        office,
        owner.membership().getId());
  }

  private void share(String type, long id) {
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at, can_edit) VALUES (?, ?, ?, ?, ?, now(),"
            + " false)",
        office,
        type,
        id,
        me,
        them);
  }

  private JsonNode ok(RequestBuilder request) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private String body(RequestBuilder request) throws Exception {
    return ok(request).toString();
  }

  private static List<Long> ids(JsonNode page, String key) {
    return page.get("items").valueStream().map(item -> item.get(key).longValue()).toList();
  }

  private long lease(long property, long manager) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/properties/" + property + "/contracts",
                        "{\"dealType\":\"JEONSE\",\"managingMembershipId\":"
                            + manager
                            + ",\"signedDate\":\""
                            + today()
                            + "\",\"depositAmount\":300000000,\"balanceDueDate\":\""
                            + today()
                            + "\",\"leaseStartDate\":\""
                            + today().minusYears(1)
                            + "\",\"leaseEndDate\":\""
                            + today().plusDays(30)
                            + "\",\"sellerLandlordParties\":[{\"name\":\"박임대\"}],"
                            + "\"buyerTenantParties\":[{\"name\":\"정임차\"}]}",
                        ownerCookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("contractId")
        .longValue();
  }

  private long visit(long customer, long manager, long property) throws Exception {
    return createCoordination(
            ownerCookie, customer, manager, today(), today().plusDays(3), property)
        .get("coordinationId")
        .longValue();
  }

  private void confirmVisit(long coordination, int hour) {
    Long item =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
                + " scheduled_start_at, scheduled_end_at, sort_order) SELECT ?, ?, id, ?, ?, 1"
                + " FROM visit_candidate_property WHERE coordination_id = ? RETURNING id",
            Long.class,
            coordination,
            office,
            Timestamp.from(today().atTime(hour, 0).atZone(KST).toInstant()),
            Timestamp.from(today().atTime(hour, 30).atZone(KST).toInstant()),
            coordination);
    transactionTemplate.executeWithoutResult(status -> visitWorkHooks.scheduleItemConfirmed(item));
  }

  private long manualTask(String title, long assignee, long customer) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, status, due_date,"
                + " related_customer_id, source_type) VALUES (?, ?, ?, 'TODO', ?, ?, 'MANUAL')"
                + " RETURNING id",
            Long.class,
            office,
            title,
            assignee,
            Date.valueOf(today()),
            customer);
    return id == null ? -1 : id;
  }

  @Test
  void 방문과_계약에서_저절로_생긴_업무_제목도_볼_수_없는_매물_이름을_가린다() throws Exception {
    long hidden = property("나루 매물", them);
    confirmVisit(visit(myCustomer, me, hidden), 11);
    lease(hidden, me);
    assertThat(body(authedGet("/api/tasks", cookie)))
        .contains("방문 안내 · 나루 매물", "잔금 예정 · 나루 매물", "임대 만기 · 나루 매물");
    narrow();

    JsonNode tasks = ok(authedGet("/api/tasks", cookie));
    assertThat(tasks.get("items")).hasSize(3);
    assertThat(tasks.toString())
        .contains(
            "방문 안내 · " + HIDDEN_PROPERTY,
            "잔금 예정 · " + HIDDEN_PROPERTY,
            "임대 만기 · " + HIDDEN_PROPERTY);
    for (String path :
        List.of(
            "/api/tasks",
            "/api/home",
            "/api/home/overview",
            "/api/home/calendar?date=" + today(),
            "/api/calendar/items?from=" + today() + "&to=" + today().plusDays(40),
            "/api/customers/" + myCustomer,
            "/api/customers/" + myCustomer + "/timeline")) {
      assertThat(body(authedGet(path, cookie))).as(path).doesNotContain("나루");
    }
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT title FROM task WHERE office_id = ?", String.class, office))
        .allMatch(title -> title.endsWith("나루 매물"));
    assertThat(ids(ok(authedGet("/api/tasks?q=나루", cookie)), "taskId")).isEmpty();
    assertThat(ids(ok(authedGet("/api/tasks?q=나루", ownerCookie)), "taskId")).hasSize(3);

    for (Long id : ids(tasks, "taskId")) {
      assertThat(body(authedGet("/api/tasks/" + id, cookie))).doesNotContain("나루");
      assertThat(
              body(
                  jsonPatchAs(
                      "/api/tasks/" + id,
                      "{\"status\":\"DONE\"}",
                      cookie,
                      jdbcTemplate.queryForObject(
                          "SELECT version FROM task WHERE id = ?", Long.class, id))))
          .contains(HIDDEN_PROPERTY)
          .doesNotContain("나루");
    }

    share("PROPERTY", hidden);
    assertThat(body(authedGet("/api/tasks/" + ids(tasks, "taskId").getFirst(), cookie)))
        .contains("나루 매물");
  }

  @Test
  void 함께_볼_수_있게_올린_업무는_범위를_좁혀도_열리고_올리지_않은_남의_업무는_열리지_않는다() throws Exception {
    long opened = manualTask("올린 업무", them, myCustomer);
    long kept = manualTask("남의 업무", them, myCustomer);
    jdbcTemplate.update(
        "INSERT INTO open_task (task_id, office_id, opened_by_membership_id, opened_at) VALUES"
            + " (?, ?, ?, now())",
        opened,
        office,
        them);
    narrow();

    assertThat(body(authedGet("/api/tasks/" + opened, cookie))).contains("올린 업무");
    mockMvc.perform(authedGet("/api/tasks/" + kept, cookie)).andExpect(status().isNotFound());
  }

  @Test
  void 만기_알림은_범위를_좁히면_볼_수_없는_매물_이름과_남의_계약을_보여_주지_않는다() throws Exception {
    long kept = lease(property("나루 매물", them), me);
    long moved = lease(property("다솜 매물", them), me);
    expiryNoticeService.publishDue();
    assertThat(body(authedGet("/api/notifications", cookie))).contains("나루 매물", "다솜 매물");
    jdbcTemplate.update("UPDATE contract SET managing_membership_id = ? WHERE id = ?", them, moved);
    Long movedNotice =
        jdbcTemplate.queryForObject(
            "SELECT id FROM notification WHERE target_id = ? AND recipient_user_id = ? AND"
                + " notification_type = 'CONTRACT_EXPIRY'",
            Long.class,
            moved,
            mine.user().getId());
    assertThat(ids(ok(authedGet("/api/notifications", cookie)), "notificationId"))
        .contains(movedNotice);
    narrow();

    JsonNode notices = ok(authedGet("/api/notifications", cookie));
    assertThat(notices.toString())
        .contains(HIDDEN_PROPERTY + " 계약의 임대차 만기가")
        .doesNotContain("나루", "다솜");
    assertThat(ids(notices, "notificationId")).doesNotContain(movedNotice);
    assertThat(
            notices
                .get("items")
                .valueStream()
                .filter(item -> "CONTRACT_EXPIRY".equals(item.get("type").asString()))
                .map(item -> item.get("targetId").longValue()))
        .containsExactly(kept);
    assertThat(notices.get("totalElements").longValue()).isEqualTo(notices.get("items").size());
    assertError(
        mockMvc.perform(jsonPostAs("/api/notifications/" + movedNotice + "/read", "", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(body(authedGet("/api/notifications", ownerCookie))).contains("나루 매물", "다솜 매물");
  }

  @Test
  void 좁혀진_담당자에게_새로_만드는_만기_알림에는_매물_이름을_적지_않고_대표에게는_적는다() throws Exception {
    long contract = lease(property("나루 매물", them), me);
    narrow();

    expiryNoticeService.publishDue();

    assertThat(noticeOf(contract, mine)).startsWith(HIDDEN_PROPERTY);
    assertThat(noticeOf(contract, owner)).startsWith("나루 매물");
  }

  private String noticeOf(long contract, TestData.Staff staff) {
    return jdbcTemplate.queryForObject(
        "SELECT message FROM notification WHERE target_id = ? AND recipient_user_id = ? AND"
            + " notification_type = 'CONTRACT_EXPIRY'",
        String.class,
        contract,
        staff.user().getId());
  }

  @Test
  void 내_고객과_내_매물의_상세와_활동에는_다른_담당자의_방문과_업무가_나오지_않는다() throws Exception {
    long myProperty = property("가람 매물", me);
    long ownVisit = visit(myCustomer, me, myProperty);
    long theirVisit = visit(myCustomer, them, myProperty);
    confirmVisit(ownVisit, 11);
    confirmVisit(theirVisit, 15);
    manualTask("내 업무", me, myCustomer);
    manualTask("남의 업무", them, myCustomer);
    long shared = manualTask("같이 보는 업무", them, myCustomer);
    share("TASK", shared);

    JsonNode before = ok(authedGet("/api/customers/" + myCustomer, cookie));
    assertThat(before.toString()).contains("남의 업무");
    assertThat(coordinations(before, "visits")).containsExactlyInAnyOrder(ownVisit, theirVisit);
    assertThat(
            coordinations(
                ok(authedGet("/api/properties/" + myProperty, cookie)), "activeCoordinations"))
        .containsExactlyInAnyOrder(ownVisit, theirVisit);
    long eventsBefore = timelineSize(cookie);
    narrow();

    JsonNode customer = ok(authedGet("/api/customers/" + myCustomer, cookie));
    assertThat(coordinations(customer, "visits")).containsExactly(ownVisit);
    assertThat(customer.toString()).contains("내 업무", "같이 보는 업무").doesNotContain("남의 업무");
    assertThat(
            coordinations(
                ok(authedGet("/api/properties/" + myProperty, cookie)), "activeCoordinations"))
        .containsExactly(ownVisit);
    assertThat(body(authedGet("/api/customers/" + myCustomer + "/timeline", cookie)))
        .contains("내 업무", "같이 보는 업무")
        .doesNotContain("남의 업무");
    assertThat(timelineSize(cookie)).isLessThan(eventsBefore);
    assertThat(timelineSize(ownerCookie)).isEqualTo(eventsBefore);
  }

  private static List<Long> coordinations(JsonNode detail, String key) {
    return detail.get(key).valueStream().map(row -> row.get("coordinationId").longValue()).toList();
  }

  private long timelineSize(Cookie viewer) throws Exception {
    return ok(authedGet("/api/customers/" + myCustomer + "/timeline?size=100", viewer))
        .get("items")
        .size();
  }

  private void recontact(String title, long assignee, int days) {
    jdbcTemplate.update(
        "UPDATE task SET task_kind = 'RECONTACT', due_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(days)),
        manualTask(title, assignee, myCustomer));
  }

  private void assertNextContact(Cookie viewer, int days) throws Exception {
    String expected = today().plusDays(days).toString();
    assertThat(ok(authedGet("/api/customers/" + myCustomer, viewer)).get("nextContactOn"))
        .hasToString("\"" + expected + "\"");
    for (JsonNode page :
        List.of(
            ok(authedGet("/api/customers", viewer)),
            ok(jsonPostAs("/api/customers/slice", "{\"criteria\":{}}", viewer)),
            ok(jsonPostAs("/api/customers/filter", "{\"criteria\":{}}", viewer)))) {
      assertThat(page.get("items").get(0).get("nextContactOn").asString()).isEqualTo(expected);
    }
  }

  @Test
  void 볼_수_없는_재연락_업무는_고객의_다음_연락일을_정하지_않는다() throws Exception {
    recontact("동료 재연락", them, 2);
    recontact("내 재연락", me, 4);
    assertNextContact(cookie, 2);

    narrow();

    assertNextContact(cookie, 4);
    assertNextContact(ownerCookie, 2);
    share(
        "TASK",
        jdbcTemplate.queryForObject(
            "SELECT id FROM task WHERE office_id = ? AND title = '동료 재연락'", Long.class, office));
    assertNextContact(cookie, 2);
  }

  @Test
  void 최근_본_고객은_병합된_뒤_마지막_고객을_볼_수_있을_때만_보인다() throws Exception {
    long merged = createCustomer(ownerCookie, "라온 고객", "010-4444-4444", me);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/home/recent",
                "{\"targetType\":\"CUSTOMER\",\"targetId\":" + merged + "}",
                cookie))
        .andExpect(status().isNoContent());
    long survivor = createCustomer(ownerCookie, "나루 고객", "010-2222-2222", them);
    mergeRow(survivor, merged, owner.membership().getId());
    long myProperty = property("가람 매물", me);
    linkOwnerOccupant(office, myProperty, merged, "OWNER", "2026-01-01");
    narrow();

    assertThat(ids(ok(authedGet("/api/properties?keyword=라온", cookie)), "propertyId")).isEmpty();
    assertThat(ok(authedGet("/api/home/overview", cookie)).get("recent").get("items")).isEmpty();
  }

  @Test
  void 좁힌_고객_검색은_이름과_전화와_병합된_이름으로_찾고_정렬과_쪽수를_지킨다() throws Exception {
    long shared = createCustomer(ownerCookie, "다솜 고객", "010-3333-3333", them);
    createCustomer(ownerCookie, "나루 고객", "010-2222-2222", them);
    long first = createCustomer(ownerCookie, "라온 손님", "010-4444-4444", me);
    long middle = createCustomer(ownerCookie, "마루 손님", "010-5555-5555", them);
    mergeRow(middle, first, owner.membership().getId());
    mergeRow(myCustomer, middle, owner.membership().getId());
    share("CUSTOMER", shared);
    share("CUSTOMER", myCustomer);
    narrow();

    assertThat(search("고객")).containsExactlyInAnyOrder(myCustomer, shared);
    assertThat(search("라온")).containsExactly(myCustomer);
    assertThat(search("마루")).containsExactly(myCustomer);
    assertThat(search("4444")).containsExactly(myCustomer);
    assertThat(search("3333")).containsExactly(shared);
    assertThat(search("나루")).isEmpty();
    assertThat(search("2222")).isEmpty();
    List<Long> expected = new ArrayList<>(List.of(myCustomer, shared));
    for (int i = 0; i < 28; i++) {
      long id = createCustomer(ownerCookie, "쪽수 고객 " + i, null, i % 2 == 0 ? me : them);
      if (i % 2 == 1) {
        share("CUSTOMER", id);
      }
      expected.add(id);
    }
    JsonNode firstPage = ok(authedGet("/api/customers?keyword=고객&size=25&page=0", cookie));
    JsonNode secondPage = ok(authedGet("/api/customers?keyword=고객&size=25&page=1", cookie));
    assertThat(firstPage.get("totalElements").longValue()).isEqualTo(30);
    List<Long> found = new ArrayList<>(ids(firstPage, "customerId"));
    assertThat(found).hasSize(25);
    found.addAll(ids(secondPage, "customerId"));
    assertThat(found).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(found)
        .containsExactlyElementsOf(
            jdbcTemplate.queryForList(
                "SELECT id FROM customer WHERE office_id = ? AND name LIKE '%고객%' AND name <>"
                    + " '나루 고객' ORDER BY updated_at DESC, id DESC",
                Long.class, office));
  }

  private List<Long> search(String keyword) throws Exception {
    return ids(ok(authedGet("/api/customers?keyword=" + keyword, cookie)), "customerId");
  }
}
