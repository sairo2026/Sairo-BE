package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class RecordChangeIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;
  private long office;
  private long member;

  @BeforeEach
  void office() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    office = owner.office().getId();
    member = owner.membership().getId();
  }

  private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(request).andExpect(status().is2xxSuccessful()).andReturn());
  }

  private static String url(String type, long id, String extra) {
    return "/api/work/changes?targetType=" + type + "&targetId=" + id + extra;
  }

  private List<String> fields(String type, long id) throws Exception {
    List<String> fields = new ArrayList<>();
    ok(authedGet(url(type, id, ""), cookie))
        .get("items")
        .forEach(
            item -> {
              List<String> names = new ArrayList<>();
              item.get("fields").forEach(name -> names.add(name.asString()));
              fields.add(String.join(",", names));
            });
    return fields;
  }

  private void patchCustomer(long customer, String body) throws Exception {
    ok(jsonPatchAs("/api/customers/" + customer, body, cookie, customerVersion(customer)));
  }

  private void patchProperty(long property, String path, String body) throws Exception {
    ok(jsonPatchAs("/api/properties/" + property + path, body, cookie, propertyVersion(property)));
  }

  @Test
  void 고객_수정은_바뀐_항목의_이름만_남기고_값은_어디에도_남기지_않는다() throws Exception {
    long customer = createCustomer(cookie, "이력 고객", "010-1111-2222", member);
    assertThat(fields("CUSTOMER", customer)).isEmpty();

    patchCustomer(customer, "{\"phone\":\"010-3333-4444\",\"memo\":\"비밀 메모\"}");
    patchCustomer(customer, "{\"phone\":\"010-3333-4444\",\"memo\":\"비밀 메모\"}");
    patchCustomer(customer, "{\"name\":\"바꾼 고객\"}");
    long condition =
        ok(jsonPostAs(
                "/api/customers/" + customer + "/demand-conditions",
                "{\"dealType\":\"SALE\"}",
                cookie))
            .get("conditionId")
            .longValue();
    assertThat(condition).isPositive();

    assertThat(fields("CUSTOMER", customer))
        .containsExactly("demandConditions", "name", "memo,phone");
    JsonNode item = ok(authedGet(url("CUSTOMER", customer, ""), cookie)).get("items").get(0);
    assertThat(item.get("actorMembershipId").longValue()).isEqualTo(member);
    assertThat(item.get("actorName").asString()).isNotBlank();
    assertThat(item.get("at").asString()).isNotBlank();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT (to_jsonb(e) - 'changed_at')::text FROM record_change_event e",
                String.class))
        .hasSize(3)
        .noneMatch(row -> row.contains("3333") || row.contains("비밀") || row.contains("바꾼"));
  }

  @Test
  void 매물은_기본_항목과_거래_제안과_종류_변경을_남긴다() throws Exception {
    long property = createProperty(cookie, "이력 매물", categoryIdOf("APARTMENT"));

    patchProperty(property, "", "{\"exclusiveAreaSqm\":84.5,\"memo\":\"현장 메모\"}");
    patchProperty(property, "", "{\"exclusiveAreaSqm\":84.50}");
    patchProperty(
        property,
        "",
        "{\"registrationStage\":\"ACTIVE\",\"address\":\"서울시 시험구 시험로 1\",\"managingMembershipId\":"
            + member
            + "}");
    long offer =
        ok(jsonPostAs(
                "/api/properties/" + property + "/offers",
                "{\"dealType\":\"SALE\",\"salePrice\":100}",
                cookie))
            .get("offerId")
            .longValue();
    patchProperty(property, "/offers/" + offer, "{\"salePrice\":100}");
    patchProperty(property, "/offers/" + offer, "{\"salePrice\":200}");
    patchProperty(property, "/category", "{\"categoryId\":" + categoryIdOf("OFFICETEL") + "}");

    assertThat(fields("PROPERTY", property))
        .containsExactly(
            "categoryId", "offers", "offers", "address,registrationStage", "exclusiveAreaSqm,memo");
  }

  @Test
  void 매물의_담당자만_비워도_수정_이력에_남는다() throws Exception {
    long property = createProperty(cookie, "담당 매물", categoryIdOf("APARTMENT"));
    patchProperty(property, "", "{\"managingMembershipId\":" + member + "}");
    assertThat(fields("PROPERTY", property)).isEmpty();

    patchProperty(property, "", "{\"managingMembershipId\":null}");
    patchProperty(property, "", "{\"managingMembershipId\":null}");

    assertThat(fields("PROPERTY", property)).containsExactly("managingMembershipId");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT managing_membership_id FROM property WHERE id = ?", Long.class, property))
        .isNull();
  }

  @Test
  void 소유자_연결은_고객과_매물_양쪽에_남는다() throws Exception {
    long customer = insertCustomer(office, member, "소유자");
    long property = createProperty(cookie, "소유 매물", categoryIdOf("APARTMENT"));
    ok(
        jsonPostAs(
            "/api/properties/" + property + "/owner-occupants",
            "{\"customerId\":" + customer + ",\"role\":\"OWNER\",\"startDate\":\"2026-01-01\"}",
            cookie));

    assertThat(fields("CUSTOMER", customer)).containsExactly("ownerOccupants");
    assertThat(fields("PROPERTY", property)).containsExactly("ownerOccupants");
  }

  @Test
  void 이력을_저장하지_못하면_수정도_되돌아간다() throws Exception {
    long customer = createCustomer(cookie, "되돌릴 고객", "010-1111-2222", member);
    jdbcTemplate.execute(
        "ALTER TABLE record_change_event ADD CONSTRAINT test_block CHECK (id < 0) NOT VALID");
    try {
      assertThat(
              mockMvc
                  .perform(
                      jsonPatchAs(
                          "/api/customers/" + customer,
                          "{\"name\":\"안 바뀔 이름\"}",
                          cookie,
                          customerVersion(customer)))
                  .andReturn()
                  .getResponse()
                  .getStatus())
          .isGreaterThanOrEqualTo(400);
    } finally {
      jdbcTemplate.execute("ALTER TABLE record_change_event DROP CONSTRAINT test_block");
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT name FROM customer WHERE id = ?", String.class, customer))
        .isEqualTo("되돌릴 고객");
  }

  @Test
  void 병합된_고객은_최종_고객의_이력을_모아_이어_읽고_병합으로_가져온_항목도_남긴다() throws Exception {
    long primary = createCustomer(cookie, "남는 고객", "010-1111-2222", member);
    long merged = createCustomer(cookie, "합친 고객", "010-3333-4444", member);
    for (int i = 0; i < 26; i++) {
      patchCustomer(merged, "{\"memo\":\"" + i + "\"}");
    }
    ok(
        jsonPostAs(
                "/api/customers/merge",
                "{\"primaryCustomerId\":"
                    + primary
                    + ",\"mergedCustomerId\":"
                    + merged
                    + ",\"conflictResolutionNote\":\"중복\",\"mergedCustomerVersion\":"
                    + customerVersion(merged)
                    + ",\"fieldChoices\":{\"phone\":\"MERGED\"}}",
                cookie)
            .header("If-Match", String.valueOf(customerVersion(primary))));

    JsonNode first = ok(authedGet(url("CUSTOMER", merged, "&size=25"), cookie));
    assertThat(first.get("items")).hasSize(25);
    assertThat(first.get("items").get(0).get("fields").get(0).asString()).isEqualTo("phone");
    assertThat(first.get("hasNext").booleanValue()).isTrue();
    JsonNode second =
        ok(
            authedGet(
                url("CUSTOMER", primary, "&size=25&cursor=" + first.get("nextCursor").asString()),
                cookie));
    assertThat(second.get("items")).hasSize(2);
    assertThat(second.get("hasNext").booleanValue()).isFalse();
  }

  @Test
  void 다른_사무소와_보조원과_볼_수_없는_기록은_막고_영구_삭제하면_함께_지운다() throws Exception {
    long customer = createCustomer(cookie, "대표 고객", "010-1111-2222", member);
    patchCustomer(customer, "{\"memo\":\"변경\"}");
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    String url = url("CUSTOMER", customer, "");
    ok(authedGet(url, cookieOf(agent)));
    assertError(
        mockMvc.perform(authedGet(url, cookieOf(newStaff(OfficeMembershipRole.OWNER)))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(authedGet(url, cookieOf(deputy))), ErrorCode.FORBIDDEN);
    assertFieldError(
        mockMvc.perform(authedGet(url("TASK", 1, ""), cookie)), "targetType", "NOT_ALLOWED");
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        office,
        member);
    assertError(mockMvc.perform(authedGet(url, cookieOf(agent))), ErrorCode.RESOURCE_NOT_FOUND);

    mockMvc
        .perform(
            deleteAs("/api/customers/" + customer, cookie)
                .header("If-Match", String.valueOf(customerVersion(customer))))
        .andExpect(status().isNoContent());
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM record_change_event", Long.class))
        .isZero();
  }
}
