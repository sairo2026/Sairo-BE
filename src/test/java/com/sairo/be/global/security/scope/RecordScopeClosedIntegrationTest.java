package com.sairo.be.global.security.scope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.sairo.be.support.ExistingAnswersTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class RecordScopeClosedIntegrationTest extends ExistingAnswersTestBase {

  @DynamicPropertySource
  static void closeScope(DynamicPropertyRegistry registry) {
    registry.add("sairo.record-scope.settings-enabled", () -> "false");
  }

  @BeforeEach
  void recentRecords() {
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " VALUES (?, ?, 'CUSTOMER', ?, now()), (?, ?, 'PROPERTY', ?, now())",
        mine.membership().getId(),
        owner.office().getId(),
        variables.get("customerId"),
        mine.membership().getId(),
        owner.office().getId(),
        variables.get("propertyId"));
  }

  private void narrow() {
    long office = owner.office().getId();
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        office,
        owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO office_record_scope_member (membership_id, office_id, staff_scope) VALUES"
            + " (?, ?, 'ASSIGNED_AND_SHARED')",
        mine.membership().getId(),
        office);
  }

  @Test
  void 스위치가_꺼져_있으면_좁힌_설정_행이_있어도_직원의_모든_조회가_그대로다() throws Exception {
    Map<String, JsonNode> before = answers(mine, RecordScopeRules.classified());
    for (String route :
        List.of(
            "GET /api/customers",
            "GET /api/customers/{customerId}",
            "GET /api/customers/{customerId}/timeline",
            "GET /api/customers/duplicate-candidates",
            "GET /api/properties",
            "GET /api/properties/{propertyId}",
            "GET /api/properties/duplicate-check",
            "GET /api/tasks",
            "GET /api/tasks/{taskId}",
            "GET /api/contracts",
            "GET /api/contracts/{contractId}",
            "GET /api/calendar/items",
            "GET /api/home/overview",
            "GET /api/visit-coordinations/{coordinationId}",
            "POST /api/customers/slice",
            "POST /api/customers/filter",
            "POST /api/properties/slice")) {
      assertThat(before.get(route).get("status").intValue()).as(route).isEqualTo(200);
      assertThat(before.get(route).toString()).as(route).contains("나루");
    }
    narrow();

    Map<String, JsonNode> after = answers(mine, RecordScopeRules.classified());

    assertThat(after).containsOnlyKeys(before.keySet());
    assertSoftly(
        softly ->
            before.forEach(
                (route, answer) ->
                    softly.assertThat(after.get(route)).as(route).isEqualTo(answer)));
  }

  @Test
  void 스위치가_꺼져_있으면_좁힌_설정_행이_있어도_지금_있는_조회의_응답은_운영과_같다() throws Exception {
    narrow();

    assertExistingAnswers();
  }
}
