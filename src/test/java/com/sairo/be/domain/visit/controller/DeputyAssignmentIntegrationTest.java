package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;

@IntegrationTest
class DeputyAssignmentIntegrationTest extends VisitIntegrationTestBase {

  private record Fixture(
      TestData.Staff owner,
      TestData.Staff deputy,
      Cookie ownerCookie,
      Cookie deputyCookie,
      long officeId) {}

  private Fixture fixture() {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    addAgentToRoster(owner.office().getId());
    return new Fixture(owner, deputy, cookieOf(owner), cookieOf(deputy), owner.office().getId());
  }

  private long customer(Fixture f, String name) {
    return insertCustomer(f.officeId(), f.owner().membership().getId(), name);
  }

  private long coordinationCount() {
    Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM visit_coordination", Long.class);
    return count == null ? -1 : count;
  }

  private String createBodyFor(long customer, Long... propertyIds) {
    return createBody(customer, null, today(), today().plusDays(5), List.of(propertyIds));
  }

  /** 중개보조원이 본인을 담당자로 직접 연 조율 건과 그 열림 이력을 만든다. */
  private long insertSelfOpenedCoordination(Fixture f, long customer, long property) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id,"
                + " status, period_start_date, period_end_date) VALUES (?, ?, ?,"
                + " 'TIME_COLLECTING', current_date, current_date + 10) RETURNING id",
            Long.class,
            f.officeId(),
            customer,
            f.deputy().membership().getId());
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1)",
        id,
        f.officeId(),
        property,
        f.officeId());
    jdbcTemplate.update(
        "INSERT INTO visit_coordination_status_history (coordination_id, from_status, to_status,"
            + " actor_membership_id, source) VALUES (?, NULL, 'TIME_COLLECTING', ?, 'STAFF')",
        id,
        f.deputy().membership().getId());
    return id == null ? -1 : id;
  }

  @Test
  void 중개보조원은_담당하지_않은_고객과_매물로_조율을_만들_수_없고_담당이_생기면_만들_수_있다() throws Exception {
    Fixture f = fixture();
    long assignedCustomer = customer(f, "담당고객");
    long otherCustomer = customer(f, "비담당고객");
    long assignedProperty = newProperty(f.ownerCookie());
    long otherProperty = newProperty(f.ownerCookie());

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(assignedCustomer, assignedProperty),
                f.deputyCookie())),
        ErrorCode.FORBIDDEN);
    assertThat(coordinationCount()).isZero();

    createCoordination(
        f.ownerCookie(),
        assignedCustomer,
        f.deputy().membership().getId(),
        today(),
        today().plusDays(5),
        assignedProperty);
    assertThat(coordinationCount()).isEqualTo(1);

    mockMvc
        .perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(assignedCustomer, assignedProperty),
                f.deputyCookie()))
        .andExpect(status().isCreated());
    assertThat(coordinationCount()).isEqualTo(2);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(assignedCustomer, assignedProperty, otherProperty),
                f.deputyCookie())),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(otherCustomer, assignedProperty),
                f.deputyCookie())),
        ErrorCode.FORBIDDEN);
    assertThat(coordinationCount()).isEqualTo(2);

    mockMvc
        .perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(otherCustomer, otherProperty),
                f.ownerCookie()))
        .andExpect(status().isCreated());
  }

  @Test
  void 중개보조원이_연_조율_건은_담당_근거가_되지_않는다() throws Exception {
    Fixture f = fixture();
    long selfCustomer = customer(f, "스스로고객");
    long selfProperty = newProperty(f.ownerCookie());
    long assignedCustomer = customer(f, "지정고객");
    long assignedProperty = newProperty(f.ownerCookie());
    long deputyId = f.deputy().membership().getId();
    insertSelfOpenedCoordination(f, selfCustomer, selfProperty);
    createCoordination(
        f.ownerCookie(),
        assignedCustomer,
        deputyId,
        today(),
        today().plusDays(5),
        assignedProperty);

    assertError(
        mockMvc.perform(
            authedGet("/api/customers/" + selfCustomer + "/assistant-view", f.deputyCookie())),
        ErrorCode.FORBIDDEN);
    mockMvc
        .perform(
            authedGet("/api/customers/" + assignedCustomer + "/assistant-view", f.deputyCookie()))
        .andExpect(status().isOk());
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks",
                taskBody(deputyId, "relatedCustomerId", selfCustomer),
                f.deputyCookie())),
        "relatedCustomerId",
        "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks",
                taskBody(deputyId, "relatedPropertyId", selfProperty),
                f.deputyCookie())),
        "relatedPropertyId",
        "INVALID_VALUE");
    mockMvc
        .perform(
            jsonPostAs(
                "/api/tasks",
                taskBody(deputyId, "relatedCustomerId", assignedCustomer),
                f.deputyCookie()))
        .andExpect(status().isCreated());
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(selfCustomer, selfProperty),
                f.deputyCookie())),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void 중개보조원은_이미_담당인_매물만_후보로_더할_수_있다() throws Exception {
    Fixture f = fixture();
    long customer = customer(f, "담당고객");
    long otherCustomer = customer(f, "다른고객");
    long deputyId = f.deputy().membership().getId();
    long first = newProperty(f.ownerCookie());
    long assignedElsewhere = newProperty(f.ownerCookie());
    long unassigned = newProperty(f.ownerCookie());
    long coordinationId =
        createCoordination(f.ownerCookie(), customer, deputyId, today(), today().plusDays(5), first)
            .get("coordinationId")
            .longValue();
    createCoordination(
        f.ownerCookie(), otherCustomer, deputyId, today(), today().plusDays(5), assignedElsewhere);
    String url = "/api/visit-coordinations/" + coordinationId + "/candidate-properties";

    assertError(
        mockMvc.perform(jsonPostAs(url, "{\"propertyId\":" + unassigned + "}", f.deputyCookie())),
        ErrorCode.FORBIDDEN);
    assertThat(candidateCount(coordinationId)).isEqualTo(1);
    mockMvc
        .perform(jsonPostAs(url, "{\"propertyId\":" + assignedElsewhere + "}", f.deputyCookie()))
        .andExpect(status().isCreated());
    assertThat(candidateCount(coordinationId)).isEqualTo(2);
    mockMvc
        .perform(jsonPostAs(url, "{\"propertyId\":" + unassigned + "}", f.ownerCookie()))
        .andExpect(status().isCreated());
  }

  @Test
  void 다른_사무소의_고객과_매물은_담당_여부와_무관하게_거절한다() throws Exception {
    Fixture f = fixture();
    TestData.Staff foreignOwner = newStaff(OfficeMembershipRole.OWNER);
    long foreignCustomer =
        insertCustomer(foreignOwner.office().getId(), foreignOwner.membership().getId(), "타사고객");
    long foreignProperty = newProperty(cookieOf(foreignOwner));
    long customer = customer(f, "담당고객");
    long property = newProperty(f.ownerCookie());
    createCoordination(
        f.ownerCookie(),
        customer,
        f.deputy().membership().getId(),
        today(),
        today().plusDays(5),
        property);
    long before = coordinationCount();

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(foreignCustomer, property),
                f.deputyCookie())),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations",
                createBodyFor(customer, foreignProperty),
                f.deputyCookie())),
        ErrorCode.CANDIDATE_NOT_ALLOWED);
    assertThat(coordinationCount()).isEqualTo(before);
  }

  @Test
  void 취소된_조율_복제도_담당_근거가_있는_고객과_매물만_허용한다() throws Exception {
    Fixture f = fixture();
    long customer = customer(f, "담당고객");
    long property = newProperty(f.ownerCookie());
    long selfCustomer = customer(f, "스스로고객");
    long selfProperty = newProperty(f.ownerCookie());
    long assigned =
        createCoordination(
                f.ownerCookie(),
                customer,
                f.deputy().membership().getId(),
                today(),
                today().plusDays(5),
                property)
            .get("coordinationId")
            .longValue();
    long selfOpened = insertSelfOpenedCoordination(f, selfCustomer, selfProperty);
    setCoordinationStatus(assigned, "CANCELLED");
    setCoordinationStatus(selfOpened, "CANCELLED");
    String body =
        "{\"periodStartDate\":\""
            + today().plusDays(1)
            + "\",\"periodEndDate\":\""
            + today().plusDays(8)
            + "\"}";

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/visit-coordinations/" + selfOpened + "/clone", body, f.deputyCookie())),
        ErrorCode.FORBIDDEN);
    mockMvc
        .perform(
            jsonPostAs("/api/visit-coordinations/" + assigned + "/clone", body, f.deputyCookie()))
        .andExpect(status().isOk());
  }

  private void assertViewForbidden(long customer, Cookie cookie) throws Exception {
    assertError(
        mockMvc.perform(authedGet("/api/customers/" + customer + "/assistant-view", cookie)),
        ErrorCode.FORBIDDEN);
  }

  private void assertViewAllowed(long customer, Cookie cookie) throws Exception {
    mockMvc
        .perform(authedGet("/api/customers/" + customer + "/assistant-view", cookie))
        .andExpect(status().isOk());
  }

  @Test
  void API로_만든_조율은_개설_이력에_중개보조원이_남고_담당_근거에서_제외된다() throws Exception {
    Fixture f = fixture();
    long deputyId = f.deputy().membership().getId();
    long customer = customer(f, "담당고객");
    long property = newProperty(f.ownerCookie());
    long assigned =
        createCoordination(
                f.ownerCookie(), customer, deputyId, today(), today().plusDays(5), property)
            .get("coordinationId")
            .longValue();
    long selfOpened =
        createCoordination(f.deputyCookie(), customer, null, today(), today().plusDays(3), property)
            .get("coordinationId")
            .longValue();
    Long actor =
        jdbcTemplate.queryForObject(
            "SELECT actor_membership_id FROM visit_coordination_status_history"
                + " WHERE coordination_id = ? AND from_status IS NULL",
            Long.class,
            selfOpened);
    assertThat(actor).isEqualTo(deputyId);
    assertViewAllowed(customer, f.deputyCookie());

    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        f.owner().membership().getId(),
        assigned);

    assertViewForbidden(customer, f.deputyCookie());
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks", taskBody(deputyId, "relatedCustomerId", customer), f.deputyCookie())),
        "relatedCustomerId",
        "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks", taskBody(deputyId, "relatedPropertyId", property), f.deputyCookie())),
        "relatedPropertyId",
        "INVALID_VALUE");
  }

  @Test
  void 다른_구성원이_담당자로_바꾼_조율은_담당으로_인정하고_개설_이력이_없는_행은_제외한다() throws Exception {
    Fixture f = fixture();
    long deputyId = f.deputy().membership().getId();
    long customer = customer(f, "인계고객");
    long property = newProperty(f.ownerCookie());
    long ownerOpened =
        createCoordination(f.ownerCookie(), customer, null, today(), today().plusDays(5), property)
            .get("coordinationId")
            .longValue();
    assertViewForbidden(customer, f.deputyCookie());

    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        deputyId,
        ownerOpened);
    assertViewAllowed(customer, f.deputyCookie());

    long historyless = customer(f, "이력없는고객");
    jdbcTemplate.update(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date) VALUES (?, ?, ?, 'TIME_COLLECTING',"
            + " current_date, current_date + 10)",
        f.officeId(),
        historyless,
        deputyId);
    assertViewForbidden(historyless, f.deputyCookie());

    long handedOver = customer(f, "자기개설고객");
    long handedProperty = newProperty(f.ownerCookie());
    insertSelfOpenedCoordination(f, handedOver, handedProperty);
    assertViewForbidden(handedOver, f.deputyCookie());
    TestData.Staff other = staffIn(f.owner().office(), OfficeMembershipRole.DEPUTY);
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE customer_id = ?",
        other.membership().getId(),
        handedOver);
    assertViewAllowed(handedOver, cookieOf(other));
  }

  private long candidateCount(long coordinationId) {
    Long count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM visit_candidate_property WHERE coordination_id = ?",
            Long.class,
            coordinationId);
    return count == null ? -1 : count;
  }

  private static String taskBody(long assignee, String relatedField, long relatedId) {
    return "{\"title\":\"연결 업무\",\"assigneeMembershipId\":"
        + assignee
        + ",\"dueDate\":\""
        + today()
        + "\",\""
        + relatedField
        + "\":"
        + relatedId
        + "}";
  }
}
