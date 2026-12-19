package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
          {"ENTERPRISE_LEAD_CLOSED", 5, "CLOSED_AT"},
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

  private long lead(
      String status, int daysSinceSubmission, Integer closedDaysAgo, String contractRef) {
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO enterprise_lead (company_name, contact_name, contact_phone,"
                + " contact_email, branch_count, expected_seats, migration_needed, content,"
                + " tracking_key_hash, status, assigned_operator_id, contract_reference,"
                + " contracted_at, closed_reason, closed_from_status, closed_at, created_at,"
                + " updated_at) VALUES ('시험사', '담당', '010-0000-0000', 'lead@example.test', 1, 1,"
                + " false, '내용', ?, ?, ?, ?, ?, ?, ?, ?, now() - (? * interval '1 day'), now())"
                + " RETURNING id",
            Long.class,
            "h" + System.nanoTime() + "0".repeat(40),
            status,
            "RECEIVED".equals(status) ? null : operatorId,
            contractRef,
            contractRef == null ? null : Timestamp.from(Instant.now()),
            "CLOSED".equals(status) ? "OTHER" : null,
            "CLOSED".equals(status) ? "RECEIVED" : null,
            "CLOSED".equals(status)
                ? Timestamp.from(Instant.now().minus(closedDaysAgo, ChronoUnit.DAYS))
                : null,
            daysSinceSubmission);
    jdbcTemplate.update(
        "INSERT INTO enterprise_lead_status_history (lead_id, event_type, from_status, to_status,"
            + " actor_type, created_at) VALUES (?, 'RECEIVED', NULL, 'RECEIVED', 'CUSTOMER',"
            + " now() - (? * interval '1 day'))",
        id,
        daysSinceSubmission);
    jdbcTemplate.update(
        "INSERT INTO enterprise_lead_notification (lead_id, recipient) VALUES (?,"
            + " 'ops@example.test')",
        id);
    return id;
  }

  private long quote(long leadId, int version, Instant issued, Instant accepted, Instant rejected) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO enterprise_quote (lead_id, version_no, office_count, seat_count, amount,"
            + " service_scope, tax_amount, delivery_due_at, payment_method, refund_terms,"
            + " issued_at, expires_at, accepted_at, rejected_at, issued_by_operator_id)"
            + " VALUES (?, ?, 1, 1, 0, '범위', 0, current_date, 'CARD', '환불', ?, ?, ?, ?, ?)"
            + " RETURNING id",
        Long.class,
        leadId,
        version,
        Timestamp.from(issued),
        Timestamp.from(issued.plus(14, ChronoUnit.DAYS)),
        accepted == null ? null : Timestamp.from(accepted),
        rejected == null ? null : Timestamp.from(rejected),
        operatorId);
  }

  private List<Map<String, Object>> identity(long id) {
    return jdbcTemplate.queryForList(
        "SELECT company_name, contact_name, contact_phone, contact_email, content, closed_note,"
            + " status, contract_reference, tracking_key_hash FROM enterprise_lead WHERE id = ?",
        id);
  }

  private void assertBlank(long id) {
    Map<String, Object> row = identity(id).get(0);
    assertThat(row.get("company_name")).isEqualTo("");
    assertThat(row.get("contact_name")).isEqualTo("");
    assertThat(row.get("contact_phone")).isEqualTo("");
    assertThat(row.get("contact_email")).isEqualTo("");
    assertThat(row.get("content")).isEqualTo("");
    assertThat(row.get("closed_note")).isNull();
    assertThat(row.get("contract_reference")).isIn(null, "");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM enterprise_lead_status_history WHERE lead_id = ? AND reason"
                    + " IS NOT NULL",
                Long.class,
                id))
        .isZero();
  }

  private void assertIntact(long id) {
    Map<String, Object> row = identity(id).get(0);
    assertThat(row.get("company_name")).isEqualTo("시험사");
    assertThat(row.get("contact_email")).isEqualTo("lead@example.test");
    assertThat(row.get("content")).isEqualTo("내용");
  }

  @Test
  void 도입_문의는_종료_5일_뒤와_마지막_응대_1년_뒤_지우고_계약_수락_건은_식별정보만_비운다() {
    lead("CLOSED", 3000, 10, null);
    long closedRecent = lead("CLOSED", 10, 2, null);
    lead("RECEIVED", 400, null, null);
    long recent = lead("RECEIVED", 10, null, null);
    long contracted = lead("CONTRACTED", 400, null, "C-1");
    long accepted = lead("ACCEPTED", 400, null, null);
    long closedWithAcceptedQuote = lead("CLOSED", 3000, 30, null);
    Instant quoteAccepted = Instant.now().minus(31, ChronoUnit.DAYS);
    quote(closedWithAcceptedQuote, 1, quoteAccepted.minus(1, ChronoUnit.DAYS), quoteAccepted, null);
    long recentContracted = lead("CONTRACTED", 10, null, "C-2");

    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(4);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(4);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);

    assertThat(jdbcTemplate.queryForList("SELECT id FROM enterprise_lead ORDER BY id", Long.class))
        .containsExactlyInAnyOrder(
            closedRecent, recent, contracted, accepted, closedWithAcceptedQuote, recentContracted);
    for (long id : new long[] {contracted, accepted, closedWithAcceptedQuote}) {
      assertBlank(id);
    }
    for (long id : new long[] {closedRecent, recent, recentContracted}) {
      assertIntact(id);
    }
    Map<String, Object> kept = identity(contracted).get(0);
    assertThat(kept.get("status")).isEqualTo("CONTRACTED");
    assertThat(kept.get("contract_reference")).isEqualTo("");
    assertThat(kept.get("tracking_key_hash")).isNotNull();
    assertThat(count("enterprise_quote")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT lead_id FROM enterprise_lead_status_history ORDER BY lead_id",
                Long.class))
        .containsExactlyInAnyOrder(
            closedRecent, recent, contracted, accepted, closedWithAcceptedQuote, recentContracted);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isZero();
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isZero();
  }

  @Test
  void 백업_복원으로_식별정보가_돌아오면_같은_조건으로_다시_비운다() {
    long contracted = lead("CONTRACTED", 400, null, "C-3");
    jdbcTemplate.update("UPDATE enterprise_lead SET closed_note = NULL WHERE id = ?", contracted);
    purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now());
    assertBlank(contracted);

    jdbcTemplate.update(
        "UPDATE enterprise_lead SET company_name = '복원사', contact_name = '복원', contact_phone ="
            + " '010-1111-2222', contact_email = 'restored@example.test', content = '복원 내용'"
            + " WHERE id = ?",
        contracted);
    jdbcTemplate.update(
        "UPDATE enterprise_lead_status_history SET reason = '복원 사유' WHERE lead_id = ?", contracted);
    jdbcTemplate.update(
        "UPDATE enterprise_lead SET contract_reference = '홍길동 010-1111-2222' WHERE id = ?",
        contracted);

    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertBlank(contracted);
    assertThat(identity(contracted).get(0).get("contract_reference")).isEqualTo("");

    jdbcTemplate.update(
        "UPDATE enterprise_lead SET contract_reference = 'C-2026-0042' WHERE id = ?", contracted);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertBlank(contracted);

    jdbcTemplate.update(
        "UPDATE enterprise_lead_status_history SET reason = '이력만 복원' WHERE lead_id = ?",
        contracted);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
    assertBlank(contracted);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isZero();
  }

  @Test
  void 내부_배정과_상담과_알림은_최초_접수부터의_보관_상한을_미루지_못한다() {
    long old = lead("CONSULTING", 400, null, null);
    long noHistory = lead("RECEIVED", 400, null, null);
    long recent = lead("CONSULTING", 10, null, null);
    jdbcTemplate.update("DELETE FROM enterprise_lead_status_history WHERE lead_id = ?", noHistory);
    for (long id : new long[] {old, recent}) {
      jdbcTemplate.update(
          """
          INSERT INTO enterprise_lead_status_history
            (lead_id, event_type, from_status, to_status, actor_type,
             actor_operator_id, assigned_operator_id, reason, created_at)
          VALUES (?, 'ASSIGNED', 'RECEIVED', 'ASSIGNED', 'OPERATOR', ?, ?, NULL,
                    now() - interval '3 hours'),
                 (?, 'REASSIGNED', 'ASSIGNED', 'ASSIGNED', 'OPERATOR', ?, ?, '내부 메모',
                    now() - interval '2 hours'),
                 (?, 'CONSULTATION_STARTED', 'ASSIGNED', 'CONSULTING', 'OPERATOR', ?, NULL, NULL,
                    now() - interval '1 hour')
          """,
          id,
          operatorId,
          operatorId,
          id,
          operatorId,
          operatorId,
          id,
          operatorId);
      jdbcTemplate.update(
          "UPDATE enterprise_lead_notification SET sent_at = now() WHERE lead_id = ?", id);
    }
    jdbcTemplate.update(
        "UPDATE enterprise_lead SET updated_at = now() - interval '900 days' WHERE id = ?", recent);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(2);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(2);
    assertThat(identity(old)).isEmpty();
    assertThat(identity(noHistory)).isEmpty();
    assertIntact(recent);
  }

  @Test
  void usesTheActualResponseInsteadOfItsRecordingTimeAndStillHonorsTheClosureCap() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    long currentResponse = lead("CONSULTING", 400, null, null);
    long oldResponseRecordedNow = lead("CONSULTING", 420, null, null);
    long closed = lead("CLOSED", 20, 6, null);
    for (long id : new long[] {currentResponse, oldResponseRecordedNow, closed}) {
      long days = id == oldResponseRecordedNow ? 370 : 10;
      jdbcTemplate.update(
          """
          INSERT INTO enterprise_lead_response
            (lead_id, responded_at, channel, recorded_by_operator_id, recorded_at)
          VALUES (?, ?, 'PHONE', ?, ?)
          """,
          id,
          Timestamp.from(now.minus(days, ChronoUnit.DAYS)),
          operatorId,
          Timestamp.from(now));
    }
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(2);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(2);
    assertIntact(currentResponse);
    assertThat(identity(oldResponseRecordedNow)).isEmpty();
    assertThat(identity(closed)).isEmpty();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT lead_id FROM enterprise_lead_response ORDER BY lead_id", Long.class))
        .containsExactly(currentResponse);
  }

  @Test
  void 공개_견적과_실제_수락은_각각_응대_시각부터_365일을_계산한다() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Instant published = now.minus(365, ChronoUnit.DAYS);
    long quoted = lead("QUOTED", 400, null, null);
    long accepted = lead("ACCEPTED", 400, null, null);
    quote(quoted, 1, published, null, null);
    long acceptedQuote = quote(accepted, 1, published.minus(1, ChronoUnit.DAYS), published, null);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, now.minusSeconds(1))).isZero();
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(2);
    assertThat(identity(quoted)).isEmpty();
    assertBlank(accepted);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT version_no, issued_at, accepted_at, service_scope, refund_terms"
                    + " FROM enterprise_quote WHERE id = ? AND lead_id = ?",
                acceptedQuote,
                accepted))
        .containsEntry("version_no", 1)
        .containsEntry("accepted_at", Timestamp.from(published))
        .containsEntry("service_scope", "범위")
        .containsEntry("refund_terms", "환불");
  }

  @Test
  void 종결과_거절과_계약의_5일_기한은_응대_1년보다_먼저_적용한다() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Instant terminal = now.minus(5, ChronoUnit.DAYS);
    long closed = lead("CLOSED", 20, 5, null);
    long rejected = lead("REJECTED", 20, null, null);
    long contracted = lead("CONTRACTED", 20, null, "C-1");
    quote(rejected, 1, terminal.minus(1, ChronoUnit.DAYS), null, terminal);
    jdbcTemplate.update(
        "UPDATE enterprise_lead SET closed_at = ? WHERE id = ?", Timestamp.from(terminal), closed);
    jdbcTemplate.update(
        "UPDATE enterprise_lead SET contracted_at = ? WHERE id = ?",
        Timestamp.from(terminal),
        contracted);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, now.minusSeconds(1))).isZero();
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(3);
    assertThat(identity(closed)).isEmpty();
    assertThat(identity(rejected)).isEmpty();
    assertBlank(contracted);
  }

  @Test
  void 이미_끝난_접수_보관_상한은_나중에_종결해도_연장되지_않는다() {
    Instant now = Instant.now();
    long id = lead("CLOSED", 400, 1, null);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(1);
    assertThat(identity(id)).isEmpty();
  }

  @Test
  void 계약_연결_문의에서_수락한_원문을_유지하고_그_밖의_견적_자유_입력은_비운다() {
    Instant now = Instant.now();
    long leadId = lead("CLOSED", 90, 10, null);
    Instant issued = now.minus(30, ChronoUnit.DAYS);
    long accepted = quote(leadId, 1, issued, issued.plus(1, ChronoUnit.DAYS), null);
    long unaccepted = quote(leadId, 2, issued.plus(2, ChronoUnit.DAYS), null, null);
    jdbcTemplate.update(
        "UPDATE enterprise_quote SET service_scope = '이전 문의자 메일 old@example.test',"
            + " refund_terms = '연락처 010-0000-0000' WHERE id = ?",
        unaccepted);

    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(1);
    assertBlank(leadId);
    assertThat(quoteText(accepted)).containsExactly("범위", "환불", "CARD");
    assertThat(quoteText(unaccepted)).containsExactly("", "", "");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT version_no FROM enterprise_quote WHERE id = ?", Integer.class, unaccepted))
        .isEqualTo(2);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isZero();

    jdbcTemplate.update(
        "UPDATE enterprise_quote SET refund_terms = '복원된 연락처' WHERE id = ?", unaccepted);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, now)).isEqualTo(1);
    assertThat(quoteText(accepted)).containsExactly("범위", "환불", "CARD");
    assertThat(quoteText(unaccepted)).containsExactly("", "", "");
  }

  private List<String> quoteText(long quoteId) {
    return jdbcTemplate.queryForObject(
        "SELECT service_scope, refund_terms, payment_method FROM enterprise_quote WHERE id = ?",
        (rs, row) -> List.of(rs.getString(1), rs.getString(2), rs.getString(3)),
        quoteId);
  }

  @Test
  void 한_번에_지우는_행_수는_상한까지이고_미리보기_건수와_같으며_나머지는_다음_실행이_지운다() {
    lead("RECEIVED", 400, null, null);
    lead("RECEIVED", 401, null, null);
    lead("RECEIVED", 402, null, null);

    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(2);
    assertThat(purger.execute(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(2);
    assertThat(count("enterprise_lead")).isEqualTo(1);
    assertThat(purger.dueCount(RetentionGroupPurger.ENTERPRISE_LEAD, Instant.now())).isEqualTo(1);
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

  @Test
  void 사무소가_종료된_지_보관_기간이_지나면_유효한_동의_증거도_지운다() {
    var closed = newStaff(OfficeMembershipRole.OWNER);
    var open = newStaff(OfficeMembershipRole.OWNER);
    guestEvent(closed.office().getId(), "1", "CUSTOMER_EMAIL_VERIFICATION", "CONSENT", 10);
    guestEvent(open.office().getId(), "2", "CUSTOMER_EMAIL_VERIFICATION", "CONSENT", 10);
    officeEvent(
        closed.office().getId(), closed.membership().getId(), closed.user().getId(), "CONSENT", 10);
    jdbcTemplate.update(
        "UPDATE office SET closed_at = now() - interval '1200 days' WHERE id = ?",
        closed.office().getId());

    assertThat(purger.execute(RetentionGroupPurger.GUEST_CONSENT_EVIDENCE, Instant.now()))
        .isEqualTo(1);
    assertThat(purger.execute(RetentionGroupPurger.OFFICE_SUBPROCESSING_CONSENT, Instant.now()))
        .isEqualTo(1);

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT office_id FROM guest_privacy_consent_event", Long.class))
        .containsExactly(open.office().getId());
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

  @Test
  void 방문_선호_파기도_상한을_지키고_미리보기_건수가_실제_삭제_건수와_같다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long membershipId = owner.membership().getId();
    for (String name : new String[] {"가", "나", "다"}) {
      preference(officeId, insertCustomer(officeId, membershipId, name), false, 1);
    }

    long preview =
        targets.dueCount(
            RetentionDeletionTargets.CUSTOMER_VISIT_PREFERENCE, officeId, Instant.now());
    long deleted =
        targets.execute(
            RetentionDeletionTargets.CUSTOMER_VISIT_PREFERENCE, officeId, Instant.now());

    assertThat(preview).isEqualTo(2);
    assertThat(deleted).isEqualTo(preview);
    assertThat(count("customer_visit_preference")).isEqualTo(1);
    assertThat(
            targets.dueOffices(RetentionDeletionTargets.CUSTOMER_VISIT_PREFERENCE, Instant.now()))
        .extracting(RetentionDeletionTargets.OfficeDue::count)
        .containsExactly(1L);
  }
}
