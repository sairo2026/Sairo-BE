package com.sairo.be.global.security.scope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.sairo.be.support.ExistingAnswersTestBase;
import com.sairo.be.support.IntegrationTest;
import java.sql.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class RecordScopePrivacyIntegrationTest extends ExistingAnswersTestBase {

  private static final List<String> CUSTOMER_DETAILS =
      List.of(
          "010-7171-7171",
          "01071717171",
          "010-6262-6262",
          "01062626262",
          "숨긴주소",
          "hidden@example.test",
          "숨긴메모",
          "숨긴상담",
          "숨긴출처");
  private static final List<String> PROPERTY_DETAILS = List.of("나루 매물", "시험로 나루", "숨긴매물메모");

  private long hiddenCustomer;
  private long myCustomer;
  private long contract;
  private long coordination;

  @BeforeEach
  void ownWorkWithHiddenRecords() {
    long office = owner.office().getId();
    long me = mine.membership().getId();
    hiddenCustomer = ((Number) variables.get("customerId")).longValue();
    long hiddenProperty = ((Number) variables.get("propertyId")).longValue();
    jdbcTemplate.update(
        "UPDATE customer SET name = '백소라', phone = '010-7171-7171', secondary_phone ="
            + " '010-6262-6262', email = 'hidden@example.test', memo = '숨긴메모 숨긴주소', data_source"
            + " = '숨긴출처' WHERE id = ?",
        hiddenCustomer);
    jdbcTemplate.update(
        "UPDATE customer_consultation SET content = '숨긴상담' WHERE customer_id = ?", hiddenCustomer);
    jdbcTemplate.update("UPDATE property SET memo = '숨긴매물메모' WHERE id = ?", hiddenProperty);
    myCustomer = id("SELECT id FROM customer WHERE office_id = ? AND name = '가람 고객'", office);
    long myProperty = id("SELECT id FROM property WHERE office_id = ? AND name = '가람 매물'", office);
    contract =
        id(
            "INSERT INTO contract (office_id, property_id, managing_membership_id, deal_type,"
                + " contract_status, sale_price, signed_date, balance_due_date,"
                + " seller_landlord_name, seller_landlord_phone, buyer_tenant_name) VALUES (?, ?,"
                + " ?, 'SALE', 'SIGNED', 500000000, ?, ?, '백소라', '010-7171-7171', '정매수')"
                + " RETURNING id",
            office,
            myProperty,
            me,
            Date.valueOf(today()),
            Date.valueOf(today().plusDays(5)));
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, phone, customer_id)"
            + " VALUES (?, 'SELLER_LANDLORD', 1, '백소라', '010-7171-7171', ?), (?, 'BUYER_TENANT',"
            + " 1, '정매수', '010-8888-8888', NULL)",
        contract,
        hiddenCustomer,
        contract);
    coordination =
        id(
            "SELECT id FROM visit_coordination WHERE office_id = ? AND manager_membership_id = ?",
            office,
            me);
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 2)",
        coordination,
        office,
        hiddenProperty,
        office);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        office,
        owner.membership().getId());
  }

  private long id(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  private void assertHidden(Map<String, JsonNode> answers) {
    assertSoftly(
        softly ->
            answers.forEach(
                (route, answer) -> {
                  softly.assertThat(answer.get("status").intValue()).as(route).isLessThan(500);
                  String text = answer.toString();
                  softly.assertThat(text).as(route).doesNotContain(CUSTOMER_DETAILS);
                  softly.assertThat(text).as(route).doesNotContain(PROPERTY_DETAILS);
                  if (!route.contains(" /api/contracts")) {
                    softly.assertThat(text).as(route).doesNotContain("백소라");
                  }
                }));
  }

  @Test
  void 맡은_계약의_당사자_이름_말고는_볼_수_없는_고객과_매물의_값이_어느_응답에도_없다() throws Exception {
    assertHidden(answers(mine, RecordScopeRules.classified()));

    variables.put("contractId", contract);
    variables.put("coordinationId", coordination);
    Map<String, JsonNode> own = answers(mine, RecordScopeRules.classified());
    assertHidden(own);
    JsonNode party = own.get("GET /api/contracts/{contractId}").at("/body/sellerLandlordParties/0");
    assertThat(party.get("name").asString()).isEqualTo("백소라");
    assertThat(party.get("phone").isNull()).isTrue();
    assertThat(party.get("phoneHidden").booleanValue()).isTrue();
    assertThat(own.get("GET /api/contracts").toString()).contains("백소라");
    assertThat(own.get("GET /api/customers/{customerId}").get("status").intValue()).isEqualTo(404);

    variables.put("customerId", myCustomer);
    assertHidden(answers(mine, RecordScopeRules.classified()));
  }

  @Test
  void 맡은_방문의_후보_개수는_그대로_보이고_볼_수_없는_후보의_이름과_주소는_가린다() throws Exception {
    variables.put("customerId", myCustomer);
    variables.put("coordinationId", coordination);
    Map<String, JsonNode> own = answers(mine, RecordScopeRules.classified());

    assertHidden(own);
    assertThat(
            own.get("GET /api/customers/{customerId}")
                .at("/body/visits/0/candidatePropertyCount")
                .intValue())
        .isEqualTo(2);
    JsonNode detail = own.get("GET /api/visit-coordinations/{coordinationId}");
    assertThat(detail.get("status").intValue()).isEqualTo(200);
    assertThat(detail.toString()).contains("권한 없는 매물");
    assertThat(answers(owner, List.of("GET /api/visit-coordinations/{coordinationId}")).toString())
        .contains("나루 매물");
  }
}
