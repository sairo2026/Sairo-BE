package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.home.service.NotificationDeliveryService;
import com.sairo.be.domain.office.service.OfficeRegistrationNotices;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class RegistrationResultNoticeDisabledIntegrationTest extends OpsIntegrationTestBase {

  @Autowired private OfficeRegistrationNotices notices;
  @Autowired private NotificationPublisher publisher;
  @Autowired private NotificationDeliveryService deliveryService;
  @Autowired private TransactionTemplate transaction;

  @Test
  void 꺼진_동안의_심사_결과는_쌓이지_않아_나중에_켜도_새_결과만_나간다() throws Exception {
    AppUser supplemented = saveEmailUser("supplemented@example.com", "010-7600-0001");
    AppUser rejected = saveEmailUser("rejected@example.com", "010-7600-0002");
    AppUser approved = saveEmailUser("approved@example.com", "010-7600-0003");
    AppUser later = saveEmailUser("later@example.com", "010-7600-0004");
    Cookie reviewer = operatorSession(createOperator("8001777", "김심사", OperatorRole.REVIEW));

    decide(
        pending(supplemented, 1),
        "request-supplement",
        "{\"reason\":\"보완\",\"supplementDueAt\":\"" + Instant.now().plusSeconds(3 * 86400) + "\"}",
        reviewer);
    decide(pending(rejected, 2), "reject", "{\"reason\":\"사유\"}", reviewer);
    transaction.executeWithoutResult(status -> notices.approved(approved.getId(), 1L, 3L));

    assertThat(count("notification")).isZero();
    assertThat(count("notification_delivery")).isZero();
    deliveryService.deliverDue();
    assertThat(mailSender.sent()).isEmpty();

    OfficeRegistrationNotices enabled = new OfficeRegistrationNotices(publisher, true);
    transaction.executeWithoutResult(status -> enabled.rejected(later.getId(), 4L));
    deliveryService.deliverDue();
    deliveryService.deliverDue();

    assertThat(count("notification")).isEqualTo(1);
    assertThat(mailSender.sent())
        .singleElement()
        .satisfies(mail -> assertThat(mail.to()).isEqualTo(later.getEmail()));
  }

  private long count(String table) {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
  }

  private void decide(long registrationId, String action, String body, Cookie reviewer)
      throws Exception {
    stepUp(reviewer);
    mockMvc
        .perform(
            jsonPost(
                "/api/ops/office-registrations/" + registrationId + "/" + action, body, reviewer))
        .andExpect(status().isOk());
  }

  private long pending(AppUser applicant, int sequence) {
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
                + " registration_authority, real_estate_license_number,"
                + " business_registration_number, requested_office_name,"
                + " requested_representative_name, requested_representative_phone,"
                + " requested_address, applicant_registration_relation) VALUES (?,"
                + " 'PENDING_REVIEW', 'INDIVIDUAL', '서울특별시 종로구', ?, ?, '시험공인중개사',"
                + " '홍대표', '02-123-4567', '서울 종로구 1', 'REPRESENTATIVE') RETURNING id",
            Long.class,
            applicant.getId(),
            "LIC-" + sequence,
            String.format("%010d", 3_000_000_000L + sequence));
    jdbcTemplate.update(
        "INSERT INTO office_registration_revision (registration_id, revision_no,"
            + " requested_office_name, requested_address) VALUES (?, 1, '시험공인중개사',"
            + " '서울 종로구 1')",
        id);
    return id;
  }
}
