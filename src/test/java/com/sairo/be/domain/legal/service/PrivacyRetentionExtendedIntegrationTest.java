package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** 확장 파기 대상이 플래그가 켜졌을 때 실제로 행을 지우고(DELETE) 상한과 보존 조건을 지키는지 확인한다. 시험 데이터만 만들고 지운다. */
@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.privacy.retention.extended-targets.enabled=true",
      "sairo.privacy.retention.max-rows-per-run=2"
    })
class PrivacyRetentionExtendedIntegrationTest extends DeskIntegrationTestBase {

  @Autowired private RetentionGroupPurger purger;
  @Autowired private RetentionDeletionTargets targets;

  private long operatorId;

  @BeforeEach
  void seedRules() {
    for (Object[] rule :
        new Object[][] {
          {"ENTERPRISE_LEAD", 365, "LAST_RESPONSE_AT"},
          {"CUSTOMER_VISIT_PREFERENCE_IDLE", 365, "LAST_USED_AT"},
          {"GUEST_CONSENT_EVIDENCE", 1095, "WITHDRAWN_AT"},
          {"OFFICE_SUBPROCESSING_CONSENT_EVENT", 1095, "WITHDRAWN_AT"}
        }) {
      jdbcTemplate.update(
          "INSERT INTO legal_retention_rule (rule_code, data_group_label, retention_days,"
              + " anchor_event, basis_note, status) VALUES (?, '시험', ?, ?, '시험', 'ASSUMPTION')",
          rule[0],
          rule[1],
          rule[2]);
    }
    operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('retention-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
  }

  private long lead(String status, int daysSinceUpdate, String contractRef) {
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO enterprise_lead (company_name, contact_name, contact_phone,"
                + " contact_email, branch_count, expected_seats, migration_needed, content,"
                + " tracking_key_hash, status, assigned_operator_id, contract_reference,"
                + " contracted_at, closed_reason, closed_from_status, closed_at, created_at,"
                + " updated_at) VALUES ('시험사', '담당', '010-0000-0000', 'lead@example.test', 1, 1,"
                + " false, '내용', ?, ?, ?, ?, ?, ?, ?, ?, now() - interval '2000 days',"
                + " now() - (? * interval '1 day')) RETURNING id",
            Long.class,
            "h" + System.nanoTime() + "0".repeat(40),
            status,
            "RECEIVED".equals(status) ? null : operatorId,
            contractRef,
            contractRef == null ? null : java.sql.Timestamp.from(Instant.now()),
            "CLOSED".equals(status) ? "OTHER" : null,
            "CLOSED".equals(status) ? "RECEIVED" : null,
            "CLOSED".equals(status) ? java.sql.Timestamp.from(Instant.now()) : null,
            daysSinceUpdate);
    jdbcTemplate.update(
        "INSERT INTO enterprise_lead_status_history (lead_id, event_type, from_status, to_status,"
            + " actor_type) VALUES (?, 'RECEIVED', NULL, 'RECEIVED', 'CUSTOMER')",
        id);
    jdbcTemplate.update(
        "INSERT INTO enterprise_lead_notification (lead_id, recipient) VALUES (?,"
            + " 'ops@example.test')",
        id);
    return id;
  }

  @Test
  void 도입_문의는_마지막_응대_1년_뒤_이력과_알림_대기열까지_지우고_계약_건과_최근_건은_남긴다() {
    lead("CLOSED", 400, null);
    lead("RECEIVED", 400, null);
    long recent = lead("RECEIVED", 10, null);
    long contracted = lead("CONTRACTED", 400, "C-1");

    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(2);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(2);

    assertThat(jdbcTemplate.queryForList("SELECT id FROM enterprise_lead ORDER BY id", Long.class))
        .containsExactly(recent, contracted);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT lead_id FROM enterprise_lead_status_history ORDER BY lead_id", Long.class))
        .containsExactly(recent, contracted);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT lead_id FROM enterprise_lead_notification ORDER BY lead_id", Long.class))
        .containsExactly(recent, contracted);
  }

  @Test
  void 한_번에_지우는_행_수는_상한까지이고_나머지는_다음_실행이_지운다() {
    lead("RECEIVED", 400, null);
    lead("RECEIVED", 401, null);
    lead("RECEIVED", 402, null);

    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(3);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(2);
    assertThat(count("enterprise_lead")).isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isZero();
    assertThat(count("enterprise_lead")).isZero();
    assertThat(count("enterprise_lead_status_history")).isZero();
    assertThat(count("enterprise_lead_notification")).isZero();
  }

  private void guestEvent(long officeId, String subject, String purpose, String type, int daysAgo) {
    jdbcTemplate.update(
        "INSERT INTO guest_privacy_consent_event (office_id, subject_type, subject_hmac,"
            + " link_kind, link_id, purpose_code, legal_basis, requirement_type, event_type,"
            + " withdrawal_channel, copy_version, copy_sha256, notice_code, notice_version,"
            + " provider_scope, recorded_at) VALUES (?, 'CUSTOMER', ?, 'CUSTOMER', 1, ?,"
            + " 'CONSENT', 'OPTIONAL', ?, ?, 'v', ?, 'GUEST_LINK_NOTICE_CUSTOMER', '1.0', 'NONE',"
            + " now() - (? * interval '1 day'))",
        officeId,
        subject.repeat(64).substring(0, 64),
        purpose,
        type,
        "WITHDRAWAL".equals(type) ? "LINK_SCREEN" : null,
        "a".repeat(64),
        daysAgo);
  }

  @Test
  void 비회원_동의_증거는_마지막_기록이_오래된_철회인_묶음만_통째로_지운다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    guestEvent(officeId, "1", "CUSTOMER_EMAIL_VERIFICATION", "CONSENT", 1500);
    guestEvent(officeId, "1", "CUSTOMER_EMAIL_VERIFICATION", "WITHDRAWAL", 1400);
    guestEvent(officeId, "2", "CUSTOMER_EMAIL_VERIFICATION", "CONSENT", 1500);
    guestEvent(officeId, "3", "CUSTOMER_EMAIL_VERIFICATION", "CONSENT", 1500);
    guestEvent(officeId, "3", "CUSTOMER_EMAIL_VERIFICATION", "WITHDRAWAL", 100);
    guestEvent(officeId, "4", "CUSTOMER_EMAIL_VERIFICATION", "CONSENT", 1500);
    guestEvent(officeId, "4", "CUSTOMER_EMAIL_VERIFICATION", "WITHDRAWAL", 1400);
    guestEvent(officeId, "4", "CUSTOMER_EMAIL_VERIFICATION", "CONSENT", 5);

    assertThat(purger.dueCount(RetentionGroupPurger.GUEST_CONSENT_EVIDENCE, Instant.now()))
        .isEqualTo(2);
    assertThat(purger.execute(RetentionGroupPurger.GUEST_CONSENT_EVIDENCE, Instant.now()))
        .isEqualTo(2);

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT left(subject_hmac, 1) FROM guest_privacy_consent_event ORDER BY 1",
                String.class))
        .containsExactly("2", "3", "4");
    assertThat(count("guest_privacy_consent_event")).isEqualTo(6);
  }

  private void officeEvent(
      long officeId, long membershipId, long userId, String type, int daysAgo) {
    jdbcTemplate.update(
        "INSERT INTO office_subprocessing_consent_event (office_id, purpose_code,"
            + " requirement_type, event_type, notice_version, provider_list_version,"
            + " notice_sha256, provider_list_sha256, copy_version, copy_sha256,"
            + " recorded_by_user_id, recorded_by_membership_id, recorded_role, recorded_at)"
            + " VALUES (?, 'SERVICE_INFRA', 'REQUIRED', ?, '1', '1', ?, ?, 'c', ?, ?, ?, 'OWNER',"
            + " now() - (? * interval '1 day'))",
        officeId,
        type,
        "a".repeat(64),
        "b".repeat(64),
        "c".repeat(64),
        userId,
        membershipId,
        daysAgo);
  }

  @Test
  void 사무소_재위탁_동의_증거도_철회로_끝난_묶음만_지우고_유효한_동의는_남긴다() {
    var closed = newStaff(OfficeMembershipRole.OWNER);
    var active = newStaff(OfficeMembershipRole.OWNER);
    officeEvent(
        closed.office().getId(),
        closed.membership().getId(),
        closed.user().getId(),
        "CONSENT",
        1500);
    officeEvent(
        closed.office().getId(),
        closed.membership().getId(),
        closed.user().getId(),
        "WITHDRAWAL",
        1400);
    officeEvent(
        active.office().getId(),
        active.membership().getId(),
        active.user().getId(),
        "CONSENT",
        1500);

    assertThat(purger.dueCount(RetentionGroupPurger.OFFICE_SUBPROCESSING_CONSENT, Instant.now()))
        .isEqualTo(2);
    assertThat(purger.execute(RetentionGroupPurger.OFFICE_SUBPROCESSING_CONSENT, Instant.now()))
        .isEqualTo(2);

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT office_id FROM office_subprocessing_consent_event", Long.class))
        .containsExactly(active.office().getId());
  }

  private void preference(long officeId, long customerId, boolean active, int daysSinceUpdate) {
    jdbcTemplate.update(
        "INSERT INTO customer_visit_preference (office_id, customer_id, preferred_weekdays,"
            + " active, retention_until, confirmed_at, updated_at) VALUES (?, ?, ?, ?,"
            + " current_date + 300, now(), now() - (? * interval '1 day'))",
        officeId,
        customerId,
        active ? "MONDAY" : "",
        active,
        daysSinceUpdate);
  }

  @Test
  void 방문_선호는_철회된_행과_1년_넘게_쓰지_않은_행을_지우고_최근_행은_남긴다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long membershipId = owner.membership().getId();
    long withdrawn = insertCustomer(officeId, membershipId, "철회");
    long idle = insertCustomer(officeId, membershipId, "미사용");
    long fresh = insertCustomer(officeId, membershipId, "최근");
    preference(officeId, withdrawn, false, 1);
    preference(officeId, idle, true, 400);
    preference(officeId, fresh, true, 3);

    assertThat(
            targets.dueCount(
                RetentionDeletionTargets.CUSTOMER_VISIT_PREFERENCE, officeId, Instant.now()))
        .isEqualTo(2);
    assertThat(
            targets.execute(
                RetentionDeletionTargets.CUSTOMER_VISIT_PREFERENCE, officeId, Instant.now()))
        .isEqualTo(2);

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT customer_id FROM customer_visit_preference", Long.class))
        .containsExactly(fresh);
  }
}
