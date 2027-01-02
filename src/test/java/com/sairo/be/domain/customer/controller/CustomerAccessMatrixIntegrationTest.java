package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.RequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.work.assigned-edit-only=true")
class CustomerAccessMatrixIntegrationTest extends CustomerIntegrationTestBase {

  private record Ids(long customer, long property, long link, long interest, long condition) {}

  @Test
  void 본문_검색과_중복_조회는_기존_응답과_사무소_경계를_유지한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(agent);
    long own =
        createCustomer(cookieOf(owner), "합성 조회", "010-9000-3000", owner.membership().getId());
    for (int i = 0; i < 2; i++) {
      var other = newStaff(OfficeMembershipRole.OWNER);
      createCustomer(cookieOf(other), "합성 조회", "010-9000-3000", other.membership().getId());
    }
    var expected =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/customers", cookie).param("keyword", "01090003000"))
                .andExpect(status().isOk())
                .andReturn());
    String search = "{\"criteria\":{\"keyword\":\"01090003000\"},\"page\":0,\"size\":25}";
    var actual =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/customers/search", search, cookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn());
    assertThat(actual).isEqualTo(expected);
    assertThat(actual.get("totalElements").longValue()).isEqualTo(1);
    assertThat(actual.get("items").get(0).get("customerId").longValue()).isEqualTo(own);
    var slice =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/customers/slice", search, cookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn());
    assertThat(slice.get("items")).isEqualTo(actual.get("items"));
    assertThat(slice.get("hasNext").booleanValue()).isFalse();
    assertThat(slice.has("totalElements")).isFalse();
    var count =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/count",
                        "{\"criteria\":{\"keyword\":\"01090003000\"}}",
                        cookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn());
    assertThat(count.get("totalElements").longValue()).isEqualTo(1);

    var legacyDuplicates =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    authedGet("/api/customers/duplicate-candidates", cookie)
                        .param("name", "합성 조회")
                        .param("phone", "010-9000-3000"))
                .andExpect(status().isOk())
                .andReturn());
    var duplicates =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/duplicate-candidates",
                        "{\"name\":\"합성 조회\",\"phone\":\"010-9000-3000\"}",
                        cookie))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn());
    assertThat(duplicates).isEqualTo(legacyDuplicates);
    mockMvc
        .perform(jsonPostAs("/api/customers/search", "{}", cookie))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/customers/search")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(search))
        .andExpect(status().isForbidden());
  }

  private Ids fixture(Cookie cookie, long membershipId, long officeId) throws Exception {
    long customer = createCustomer(cookie, "기준", "010-1111-2222", membershipId);
    long property = createProperty(cookie, "기준 매물", categoryIdOf("APARTMENT"));
    long link = linkOwnerOccupant(officeId, property, customer, "OWNER", "2024-01-01");
    Long interest =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer_property_interest (office_id, customer_id, property_id,"
                + " start_date) VALUES (?, ?, ?, '2024-01-01') RETURNING id",
            Long.class,
            officeId,
            customer,
            property);
    Long condition =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')"
                + " RETURNING id",
            Long.class,
            customer);
    return new Ids(
        customer,
        property,
        link,
        interest == null ? -1 : interest,
        condition == null ? -1 : condition);
  }

  private Map<String, Function<Cookie, RequestBuilder>> endpoints(Ids ids) {
    Map<String, Function<Cookie, RequestBuilder>> map = new LinkedHashMap<>();
    map.put("GET /api/customers", c -> authedGet("/api/customers", c));
    map.put(
        "POST /api/customers/search",
        c -> jsonPostAs("/api/customers/search", "{\"criteria\":{}}", c));
    map.put(
        "POST /api/customers/slice",
        c -> jsonPostAs("/api/customers/slice", "{\"criteria\":{}}", c));
    map.put(
        "POST /api/customers/count",
        c -> jsonPostAs("/api/customers/count", "{\"criteria\":{}}", c));
    map.put("POST /api/customers", c -> jsonPostAs("/api/customers", "{}", c));
    map.put(
        "GET /api/customers/duplicate-candidates",
        c ->
            authedGet("/api/customers/duplicate-candidates", c)
                .param("name", "가")
                .param("phone", "010"));
    map.put(
        "POST /api/customers/duplicate-candidates",
        c ->
            jsonPostAs(
                "/api/customers/duplicate-candidates", "{\"name\":\"가\",\"phone\":\"010\"}", c));
    map.put("GET /api/customers/{id}", c -> authedGet("/api/customers/" + ids.customer(), c));
    map.put(
        "PATCH /api/customers/{id}",
        c -> jsonPatchAs("/api/customers/" + ids.customer(), "{\"memo\":\"x\"}", c, 9));
    map.put(
        "POST /api/customers/{id}/restore",
        c -> jsonPostAs("/api/customers/" + ids.customer() + "/restore", "{}", c));
    map.put(
        "GET /api/customers/{id}/assistant-view",
        c -> authedGet("/api/customers/" + ids.customer() + "/assistant-view", c));
    map.put(
        "POST /api/properties/{id}/owner-occupants",
        c ->
            jsonPostAs(
                "/api/properties/" + ids.property() + "/owner-occupants",
                "{\"customerId\":"
                    + ids.customer()
                    + ",\"role\":\"OWNER\",\"startDate\":\"2024-01-01\"}",
                c));
    map.put(
        "PATCH /api/owner-occupants/{id}",
        c -> jsonPatchAs("/api/owner-occupants/" + ids.link(), "{\"endDate\":null}", c, 9));
    map.put(
        "POST /api/customers/{id}/property-interests",
        c ->
            jsonPostAs(
                "/api/customers/" + ids.customer() + "/property-interests",
                "{\"propertyId\":" + ids.property() + ",\"startDate\":\"2024-01-01\"}",
                c));
    map.put(
        "PATCH /api/customer-property-interests/{id}",
        c ->
            jsonPatchAs(
                "/api/customer-property-interests/" + ids.interest(), "{\"note\":null}", c, 9));
    map.put(
        "POST /api/customers/{id}/demand-conditions",
        c ->
            jsonPostAs(
                "/api/customers/" + ids.customer() + "/demand-conditions",
                "{\"dealType\":\"SALE\"}",
                c));
    map.put(
        "PATCH /api/demand-conditions/{id}",
        c -> jsonPatchAs("/api/demand-conditions/" + ids.condition(), "{\"rentMax\":1}", c, 9));
    map.put(
        "POST /api/demand-conditions/{id}/end",
        c ->
            jsonPostAs(
                    "/api/demand-conditions/" + ids.condition() + "/end",
                    "{\"reason\":\"FAILED\"}",
                    c)
                .header("If-Match", 9));
    map.put(
        "POST /api/demand-conditions/{id}/reopen",
        c ->
            jsonPostAs("/api/demand-conditions/" + ids.condition() + "/reopen", "{}", c)
                .header("If-Match", 9));
    map.put(
        "DELETE /api/demand-conditions/{id}",
        c -> deleteAs("/api/demand-conditions/" + ids.condition(), c).header("If-Match", 9));
    map.put(
        "GET /api/demand-conditions/{id}/candidate-properties",
        c -> authedGet("/api/demand-conditions/" + ids.condition() + "/candidate-properties", c));
    map.put(
        "GET /api/demand-conditions/{id}/matching-properties",
        c -> authedGet("/api/demand-conditions/" + ids.condition() + "/matching-properties", c));
    map.put(
        "GET /api/properties/{id}/matching-customers",
        c -> authedGet("/api/properties/" + ids.property() + "/matching-customers", c));
    map.put(
        "GET /api/demand-conditions/{id}/excluded-properties",
        c -> authedGet("/api/demand-conditions/" + ids.condition() + "/excluded-properties", c));
    map.put(
        "PUT /api/demand-conditions/{id}/excluded-properties/{propertyId}",
        c ->
            jsonPutAs(
                "/api/demand-conditions/"
                    + ids.condition()
                    + "/excluded-properties/"
                    + ids.property(),
                "{}",
                c,
                null));
    map.put(
        "DELETE /api/demand-conditions/{id}/excluded-properties/{propertyId}",
        c ->
            deleteAs(
                "/api/demand-conditions/"
                    + ids.condition()
                    + "/excluded-properties/"
                    + ids.property(),
                c));
    map.put(
        "POST /api/field-search", c -> jsonPostAs("/api/field-search", "{\"query\":\"없는 검색\"}", c));
    map.put(
        "POST /api/property-buildings/slice",
        c -> jsonPostAs("/api/property-buildings/slice", "{}", c));
    map.put(
        "POST /api/property-buildings/units",
        c -> jsonPostAs("/api/property-buildings/units", "{\"address\":\"없는 주소\"}", c));
    map.put("DELETE /api/customers/{id}", c -> deleteAs("/api/customers/" + ids.customer(), c));
    return map;
  }

  @Test
  void 로그인이_없으면_모든_엔드포인트가_401이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Ids ids = fixture(cookieOf(owner), owner.membership().getId(), owner.office().getId());
    for (var entry : endpoints(ids).entrySet()) {
      assertError(mockMvc.perform(entry.getValue().apply(null)), ErrorCode.UNAUTHENTICATED);
    }
  }

  @Test
  void 소속이_없는_회원은_모든_엔드포인트가_403이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Ids ids = fixture(cookieOf(owner), owner.membership().getId(), owner.office().getId());
    Cookie plain = kakaoSessionFor(saveEmailUser("nomember@example.com", "010-1212-3434"));
    for (var entry : endpoints(ids).entrySet()) {
      assertError(mockMvc.perform(entry.getValue().apply(plain)), ErrorCode.FORBIDDEN);
    }
  }

  @Test
  void 중개보조원은_모든_엔드포인트가_403이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Ids ids = fixture(cookieOf(owner), owner.membership().getId(), owner.office().getId());
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    for (var entry : endpoints(ids).entrySet()) {
      assertError(mockMvc.perform(entry.getValue().apply(deputy)), ErrorCode.FORBIDDEN);
    }
  }

  @Test
  void 다른_사무소_구성원은_자원_경로에서_404를_받는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Ids ids = fixture(cookieOf(owner), owner.membership().getId(), owner.office().getId());
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String before = rowsOf(ids);
    for (var entry : endpoints(ids).entrySet()) {
      if (!entry.getKey().contains("{id}")) {
        continue;
      }
      mockMvc.perform(entry.getValue().apply(foreign)).andExpect(status().isNotFound());
    }
    assertThat(rowsOf(ids)).isEqualTo(before);
  }

  private String rowsOf(Ids ids) {
    return jdbcTemplate.queryForObject(
        "SELECT (SELECT c.version || ':' || c.updated_at::text || ':' ||"
            + " coalesce(c.deleted_at::text, '-') || ':' || c.name FROM customer c WHERE c.id = ?)"
            + " || '|' || (SELECT coalesce(string_agg(o.id || ':' || o.role || ':' ||"
            + " coalesce(o.end_date::text, '-'), ',' ORDER BY o.id), '-') FROM"
            + " property_owner_occupant o WHERE o.customer_id = ?) || '|' || (SELECT"
            + " coalesce(string_agg(i.id || ':' || coalesce(i.note, '-'), ',' ORDER BY i.id), '-')"
            + " FROM customer_property_interest i WHERE i.customer_id = ?) || '|' || (SELECT"
            + " coalesce(string_agg(d.id || ':' || coalesce(d.rent_max::text, '-'), ',' ORDER BY"
            + " d.id), '-') FROM customer_demand_condition d WHERE d.customer_id = ?)",
        String.class,
        ids.customer(),
        ids.customer(),
        ids.customer(),
        ids.customer());
  }

  @Test
  void 다른_사무소_고객의_희망조건은_만들거나_바꾸거나_후보를_볼_수_없고_행도_그대로다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Ids ids = fixture(cookieOf(owner), owner.membership().getId(), owner.office().getId());
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String snapshot =
        "SELECT count(*) || ':' || coalesce(max(rent_max)::text, '-') || ':'"
            + " || string_agg(id::text, ',' ORDER BY id)"
            + " FROM customer_demand_condition WHERE customer_id = ?";
    String before = jdbcTemplate.queryForObject(snapshot, String.class, ids.customer());
    Long version =
        jdbcTemplate.queryForObject(
            "SELECT version FROM customer WHERE id = ?", Long.class, ids.customer());

    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/" + ids.customer() + "/demand-conditions",
                "{\"dealType\":\"SALE\"}",
                foreign))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/demand-conditions/" + ids.condition(),
                "{\"rentMax\":1}",
                foreign,
                version == null ? 1 : version))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(
            authedGet(
                "/api/demand-conditions/" + ids.condition() + "/candidate-properties", foreign))
        .andExpect(status().isNotFound());

    assertThat(jdbcTemplate.queryForObject(snapshot, String.class, ids.customer()))
        .isEqualTo(before);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT version FROM customer WHERE id = ?", Long.class, ids.customer()))
        .isEqualTo(version);
  }

  boolean assignedEditOnly() {
    return true;
  }

  @Test
  void 기능_조회는_담당자만_고치는지를_설정대로_알려_준다() throws Exception {
    for (var role : OfficeMembershipRole.values()) {
      mockMvc
          .perform(authedGet("/api/work/features", cookieOf(newStaff(role))))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.assignedEditOnly").value(assignedEditOnly()));
    }
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "담당 고객");
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/customers/" + customer,
                "{\"memo\":\"기능 확인\"}",
                cookieOf(agent),
                customerVersion(customer)))
        .andExpect(status().is(assignedEditOnly() ? 403 : 200));
  }

  private enum Actor {
    OWNER,
    MANAGER,
    UNASSIGNED
  }

  @ParameterizedTest
  @EnumSource(Actor.class)
  void 고객_엔드포인트는_대표와_담당자와_미담당자의_권한을_구분한다(Actor actor) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long manager =
        actor == Actor.UNASSIGNED ? owner.membership().getId() : agent.membership().getId();
    Ids ids = fixture(cookieOf(owner), manager, owner.office().getId());
    Set<String> restricted =
        Set.of(
            "PATCH /api/customers/{id}",
            "POST /api/customers/{id}/restore",
            "DELETE /api/customers/{id}");
    Cookie caller = cookieOf(actor == Actor.OWNER ? owner : agent);
    var requests = endpoints(ids);
    assertThat(requests.keySet()).containsAll(restricted);
    for (var entry : requests.entrySet()) {
      var result = mockMvc.perform(entry.getValue().apply(caller));
      if (assignedEditOnly() && actor == Actor.UNASSIGNED && restricted.contains(entry.getKey())) {
        assertError(result, ErrorCode.FORBIDDEN);
      } else {
        var response = result.andReturn().getResponse();
        assertThat(response.getStatus()).as(entry.getKey()).isBetween(200, 499).isNotIn(401, 403);
        assertThat(response.getContentAsString())
            .as(entry.getKey())
            .doesNotContain("\"UNAUTHENTICATED\"", "\"FORBIDDEN\"");
      }
    }
  }
}
