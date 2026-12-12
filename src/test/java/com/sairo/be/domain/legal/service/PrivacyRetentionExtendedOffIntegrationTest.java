package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 확장 파기 플래그가 꺼져 있으면(기본) 규칙이 있어도 대상 수는 0이고 아무것도 지우지 않는다. */
@IntegrationTest
class PrivacyRetentionExtendedOffIntegrationTest extends DeskIntegrationTestBase {

  @Autowired private RetentionGroupPurger purger;
  @Autowired private RetentionDeletionTargets targets;

  @Test
  void 플래그가_꺼져_있으면_규칙이_있어도_확장_대상은_세지도_지우지도_않는다() {
    jdbcTemplate.update(
        "INSERT INTO legal_retention_rule (rule_code, data_group_label, retention_days,"
            + " anchor_event, basis_note, status) VALUES ('ENTERPRISE_LEAD', '시험', 365,"
            + " 'LAST_RESPONSE_AT', '시험', 'ASSUMPTION'), ('CUSTOMER_VISIT_PREFERENCE_IDLE',"
            + " '시험', 365, 'LAST_USED_AT', '시험', 'ASSUMPTION')");
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long customerId = insertCustomer(officeId, owner.membership().getId(), "철회");
    jdbcTemplate.update(
        "INSERT INTO customer_visit_preference (office_id, customer_id, preferred_weekdays,"
            + " active, retention_until, confirmed_at, updated_at) VALUES (?, ?, '', false,"
            + " current_date + 300, now(), now() - interval '500 days')",
        officeId,
        customerId);

    for (String type : RetentionGroupPurger.EXTENDED) {
      assertThat(purger.dueCount(type, Instant.now())).as(type).isZero();
      assertThat(purger.execute(type, Instant.now())).as(type).isZero();
    }
    assertThat(
            targets.dueCount(
                RetentionDeletionTargets.CUSTOMER_VISIT_PREFERENCE, officeId, Instant.now()))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer_visit_preference", Long.class))
        .isEqualTo(1);
  }
}
