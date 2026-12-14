package com.sairo.be.domain.legal.service;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 보관 기간 규칙 표의 나머지 데이터군 처리기다(기술설계 3.18). 전체 단위(대상 ID 0) 파기 큐 행 하나가 한 데이터군이다. 기한이 지났더라도 다른 규칙의 행이
 * 참조하거나 처리 중인 행은 지우지 않고 다음 실행이 다시 찾는다. 규칙이 없는 데이터군은 건너뛴다. 파일은 행을 지운 뒤 저장소 포트로 지운다.
 */
@Profile("!migrate")
@Component
public class RetentionGroupPurger {

  public static final String MARKETING_NOTICE_DELIVERY = "MARKETING_NOTICE_DELIVERY";
  public static final String TERMS_AGREEMENT_RETAINED = "TERMS_AGREEMENT_RETAINED";
  public static final String OPS_AUDIT_LOG = "OPS_AUDIT_LOG";
  public static final String GUEST_INTAKE_RECORD = "GUEST_INTAKE_RECORD";
  public static final String PRIVACY_REQUEST_RECORD = "PRIVACY_REQUEST_RECORD";
  public static final String SUPPORT_INQUIRY = "SUPPORT_INQUIRY";
  public static final String REVIEW_RECORD = "REVIEW_RECORD";
  public static final String BILLING_RECORD = "BILLING_RECORD";
  public static final String TAX_DOCUMENT = "TAX_DOCUMENT";
  public static final String AUTHORITY_REQUEST = "AUTHORITY_REQUEST";
  public static final String PROVIDER_CONTRACT_COPY = "PROVIDER_CONTRACT_COPY";
  public static final String ENTERPRISE_LEAD = "ENTERPRISE_LEAD";
  public static final String GUEST_CONSENT_EVIDENCE = "GUEST_CONSENT_EVIDENCE";
  public static final String OFFICE_SUBPROCESSING_CONSENT = "OFFICE_SUBPROCESSING_CONSENT";
  static final String LEAD_CLOSED_RULE = "ENTERPRISE_LEAD_CLOSED";

  /** 플래그가 켜져 있을 때만 대상이 되는 확장 데이터군이다. */
  static final Set<String> EXTENDED =
      Set.of(ENTERPRISE_LEAD, GUEST_CONSENT_EVIDENCE, OFFICE_SUBPROCESSING_CONSENT);

  /** 파기 큐 대상 종류와 보관 기간 규칙 코드다. */
  static final Map<String, String> RULE_CODES =
      Map.ofEntries(
          Map.entry(MARKETING_NOTICE_DELIVERY, "MARKETING_NOTICE_DELIVERY"),
          Map.entry(TERMS_AGREEMENT_RETAINED, "TERMS_AGREEMENT_AFTER_WITHDRAWAL"),
          Map.entry(OPS_AUDIT_LOG, "OPS_AUDIT_LOG"),
          Map.entry(GUEST_INTAKE_RECORD, "GUEST_INTAKE_RECORD"),
          Map.entry(PRIVACY_REQUEST_RECORD, "PRIVACY_REQUEST_RECORD"),
          Map.entry(SUPPORT_INQUIRY, "SUPPORT_INQUIRY"),
          Map.entry(REVIEW_RECORD, "REVIEW_RECORD"),
          Map.entry(BILLING_RECORD, "BILLING_RECORD"),
          Map.entry(TAX_DOCUMENT, "TAX_DOCUMENT"),
          Map.entry(AUTHORITY_REQUEST, "AUTHORITY_REQUEST"),
          Map.entry(PROVIDER_CONTRACT_COPY, "PROVIDER_CONTRACT_COPY"),
          Map.entry(ENTERPRISE_LEAD, "ENTERPRISE_LEAD"),
          Map.entry(GUEST_CONSENT_EVIDENCE, "GUEST_CONSENT_EVIDENCE"),
          Map.entry(OFFICE_SUBPROCESSING_CONSENT, "OFFICE_SUBPROCESSING_CONSENT_EVENT"));

  public static final Set<String> TYPES = RULE_CODES.keySet();

  private static final String INTAKE_ELIGIBLE =
      "SELECT i.id FROM legal_guest_privacy_intake i LEFT JOIN privacy_request r ON r.id ="
          + " i.privacy_request_id WHERE (i.status = 'CLOSED' AND i.closed_at < :cutoff) OR"
          + " (i.status = 'CONVERTED' AND r.completed_at IS NOT NULL AND r.completed_at <"
          + " :cutoff)";
  private static final String PRIVACY_REQUEST_ELIGIBLE =
      "SELECT r.id FROM privacy_request r WHERE r.completed_at IS NOT NULL AND r.completed_at <"
          + " :cutoff AND NOT EXISTS (SELECT 1 FROM legal_guest_privacy_intake i WHERE"
          + " i.privacy_request_id = r.id)";
  private static final String INQUIRY_ELIGIBLE =
      "SELECT s.id FROM support_inquiry s WHERE s.status = 'CLOSED' AND s.closed_at IS NOT NULL AND"
          + " s.closed_at < :cutoff AND NOT EXISTS (SELECT 1 FROM privacy_request p WHERE"
          + " p.support_inquiry_id = s.id) AND NOT EXISTS (SELECT 1 FROM ops_approval_request a"
          + " WHERE a.linked_inquiry_id = s.id)";
  private static final String REVIEW_ELIGIBLE =
      "SELECT v.id FROM visit_review v WHERE v.submitted_at < :cutoff AND NOT EXISTS (SELECT 1 FROM"
          + " visit_review_dispute d WHERE d.review_id = v.id AND d.status = 'OPEN')";
  private static final String TERMS_ELIGIBLE =
      "SELECT ta.id FROM terms_agreement ta JOIN app_user u ON u.id = ta.user_id WHERE"
          + " u.withdrawn_at IS NOT NULL AND u.withdrawn_at < :cutoff AND NOT EXISTS (SELECT 1 FROM"
          + " consent_notice_delivery d WHERE d.terms_agreement_id = ta.id) AND NOT EXISTS (SELECT"
          + " 1 FROM subscription_purchase_consent c WHERE c.terms_agreement_id = ta.id)";
  private static final String TAX_ELIGIBLE =
      "SELECT d.id FROM tax_document d WHERE d.status IN ('ISSUED','AMENDED','CANCELLED') AND"
          + " COALESCE(d.issued_on, (d.recorded_at AT TIME ZONE 'Asia/Seoul')::date) <"
          + " :cutoffDate AND (d.retention_until IS NULL OR d.retention_until < :today)";
  private static final String AUTHORITY_ELIGIBLE =
      "SELECT id FROM legal_authority_request WHERE closed_at IS NOT NULL AND closed_at < :cutoff"
          + " AND (retention_until IS NULL OR retention_until < :today)";
  private static final String PROVIDER_COPY_ELIGIBLE =
      "SELECT id FROM legal_provider_contract_copy WHERE valid_until IS NOT NULL AND valid_until <"
          + " :cutoffDate AND (retention_until IS NULL OR retention_until < :today)";
  private static final String SUBSCRIPTION_ELIGIBLE =
      "SELECT s.id FROM subscription s WHERE s.status = 'ENDED' AND s.ended_at IS NOT NULL AND"
          + " s.ended_at < :cutoff AND NOT EXISTS (SELECT 1 FROM billing_invoice i WHERE"
          + " i.subscription_id = s.id AND (i.created_at >= :cutoff OR i.status IN"
          + " ('UNBILLED','PROCESSING','VERIFYING') OR EXISTS (SELECT 1 FROM tax_document d WHERE"
          + " d.billing_invoice_id = i.id) OR EXISTS (SELECT 1 FROM refund_request r WHERE"
          + " r.invoice_id = i.id AND r.status NOT IN ('REJECTED','COMPLETED','FAILED')) OR EXISTS"
          + " (SELECT 1 FROM refund_request r JOIN billing_withdrawal_parent_retention_pending p"
          + " ON p.refund_id = r.id WHERE r.invoice_id = i.id) OR EXISTS"
          + " (SELECT 1 FROM billing_reconciliation_entry e WHERE e.invoice_id = i.id AND"
          + " e.resolved_at IS NULL AND e.status <> 'MATCHED')))";

  private static final String LEAD_QUOTE_WITHOUT_CONTRACT_EVIDENCE =
      "q.accepted_at IS NULL AND q.billing_invoice_id IS NULL";
  private static final String LEAD_QUOTE_HAS_FREE_TEXT =
      "(q.service_scope <> '' OR q.refund_terms <> '' OR q.payment_method <> '')";

  // Published quotes, requester decisions and confirmed manual responses use the event time.
  // Internal status, notifications and the time an operator records a response do not move it.
  private static final String LEAD_SOURCE =
      """
      SELECT l.id FROM enterprise_lead l
      LEFT JOIN LATERAL (
        SELECT max(GREATEST(q.issued_at, q.accepted_at, q.rejected_at)) AS last_response_at,
               max(q.rejected_at) AS rejected_at,
               bool_or(q.billing_invoice_id IS NOT NULL OR q.accepted_at IS NOT NULL)
                   AS has_contract_evidence,
               bool_or(%s AND %s) AS has_unneeded_quote_text
        FROM enterprise_quote q WHERE q.lead_id = l.id
      ) response ON TRUE
      LEFT JOIN LATERAL (
        SELECT r.responded_at FROM enterprise_lead_response r
        WHERE r.lead_id = l.id
        ORDER BY r.responded_at DESC LIMIT 1
      ) manual_response ON TRUE
      WHERE
      """
          .formatted(LEAD_QUOTE_WITHOUT_CONTRACT_EVIDENCE, LEAD_QUOTE_HAS_FREE_TEXT);
  private static final String LEAD_DUE =
      """
      (GREATEST(l.created_at, response.last_response_at, manual_response.responded_at) <= :cutoff
       OR CASE l.status
            WHEN 'CLOSED' THEN l.closed_at
            WHEN 'REJECTED' THEN response.rejected_at
            WHEN 'CONTRACTED' THEN l.contracted_at
          END <= :closedCutoff)
      """;
  private static final String LEAD_LINKED =
      "(l.status IN ('CONTRACTED','ACCEPTED') OR COALESCE(response.has_contract_evidence, false))";
  private static final String LEAD_ELIGIBLE =
      LEAD_SOURCE + " NOT " + LEAD_LINKED + " AND " + LEAD_DUE;
  private static final String LEAD_ANONYMIZE_ELIGIBLE =
      LEAD_SOURCE
          + LEAD_LINKED
          + " AND "
          + LEAD_DUE
          + " AND (l.company_name <> '' OR l.contact_name <> '' OR l.contact_phone <> '' OR"
          + " l.contact_email <> '' OR l.content <> '' OR l.closed_note IS NOT NULL"
          + " OR (l.contract_reference IS NOT NULL AND l.contract_reference <> '')"
          + " OR response.has_unneeded_quote_text"
          + " OR EXISTS (SELECT 1 FROM enterprise_lead_status_history h"
          + " WHERE h.lead_id = l.id AND h.reason IS NOT NULL))";
  private static final String GUEST_CONSENT_ELIGIBLE =
      "SELECT x.id FROM guest_privacy_consent_event x WHERE EXISTS (SELECT 1 FROM office o WHERE"
          + " o.id = x.office_id AND o.closed_at IS NOT NULL AND o.closed_at < :cutoff) OR EXISTS"
          + " (SELECT 1 FROM (SELECT g.event_type, g.recorded_at FROM guest_privacy_consent_event"
          + " g WHERE g.office_id = x.office_id AND g.subject_hmac = x.subject_hmac AND"
          + " g.purpose_code = x.purpose_code ORDER BY g.id DESC LIMIT 1) lt WHERE lt.event_type ="
          + " 'WITHDRAWAL' AND lt.recorded_at < :cutoff)";
  private static final String OFFICE_CONSENT_ELIGIBLE =
      "SELECT x.id FROM office_subprocessing_consent_event x WHERE EXISTS (SELECT 1 FROM office o"
          + " WHERE o.id = x.office_id AND o.closed_at IS NOT NULL AND o.closed_at < :cutoff) OR"
          + " EXISTS (SELECT 1 FROM (SELECT g.event_type, g.recorded_at FROM"
          + " office_subprocessing_consent_event g WHERE g.office_id = x.office_id AND"
          + " g.purpose_code = x.purpose_code ORDER BY g.id DESC LIMIT 1) lt WHERE lt.event_type ="
          + " 'WITHDRAWAL' AND lt.recorded_at < :cutoff)";

  private final JdbcClient jdbcClient;
  private final RetentionRuleLookup ruleLookup;
  private final DeletionObjectCleanup cleanup;
  private final RetentionExtensionSettings extension;

  public RetentionGroupPurger(
      JdbcClient jdbcClient,
      RetentionRuleLookup ruleLookup,
      DeletionObjectCleanup cleanup,
      RetentionExtensionSettings extension) {
    this.jdbcClient = jdbcClient;
    this.ruleLookup = ruleLookup;
    this.cleanup = cleanup;
    this.extension = extension;
  }

  public boolean supports(String targetType) {
    return TYPES.contains(targetType);
  }

  /** 지금 지울 수 있는 행 수다. 규칙이 없으면 0이다. */
  public long dueCount(String targetType, Instant now) {
    Optional<Params> params = params(targetType, now);
    if (params.isEmpty()) {
      return 0;
    }
    Params p = params.get();
    return switch (targetType) {
      case MARKETING_NOTICE_DELIVERY ->
          count(
              "SELECT count(*) FROM consent_notice_delivery WHERE created_at < :cutoff AND status"
                  + " <> 'PENDING'",
              p);
      case TERMS_AGREEMENT_RETAINED -> count("SELECT count(*) FROM (" + TERMS_ELIGIBLE + ") x", p);
      case OPS_AUDIT_LOG ->
          count("SELECT count(*) FROM ops_audit_log WHERE created_at < :cutoff", p)
              + count("SELECT count(*) FROM ops_raw_access_grant WHERE executed_at < :cutoff", p)
              + count(
                  "SELECT count(*) FROM ops_approval_request WHERE created_at < :cutoff AND status"
                      + " <> 'PENDING'",
                  p);
      case GUEST_INTAKE_RECORD -> count("SELECT count(*) FROM (" + INTAKE_ELIGIBLE + ") x", p);
      case PRIVACY_REQUEST_RECORD ->
          count("SELECT count(*) FROM (" + PRIVACY_REQUEST_ELIGIBLE + ") x", p);
      case SUPPORT_INQUIRY -> count("SELECT count(*) FROM (" + INQUIRY_ELIGIBLE + ") x", p);
      case REVIEW_RECORD ->
          count("SELECT count(*) FROM (" + REVIEW_ELIGIBLE + ") x", p)
              + count(
                  "SELECT count(*) FROM visit_preferred_broker WHERE released_at IS NOT NULL AND"
                      + " released_at < :cutoff",
                  p)
              + count(
                  "SELECT count(*) FROM visit_selection_trust_snapshot WHERE created_at <"
                      + " :cutoff",
                  p);
      case BILLING_RECORD -> count("SELECT count(*) FROM (" + SUBSCRIPTION_ELIGIBLE + ") x", p);
      case TAX_DOCUMENT -> count("SELECT count(*) FROM (" + TAX_ELIGIBLE + ") x", p);
      case AUTHORITY_REQUEST -> count("SELECT count(*) FROM (" + AUTHORITY_ELIGIBLE + ") x", p);
      case PROVIDER_CONTRACT_COPY ->
          count("SELECT count(*) FROM (" + PROVIDER_COPY_ELIGIBLE + ") x", p);
      case ENTERPRISE_LEAD ->
          count("SELECT count(*) FROM (" + LEAD_ELIGIBLE + " ORDER BY l.id LIMIT :cap) c", p)
              + count(
                  "SELECT count(*) FROM ("
                      + LEAD_ANONYMIZE_ELIGIBLE
                      + " ORDER BY l.id LIMIT :cap) c",
                  p);
      case GUEST_CONSENT_EVIDENCE ->
          count(
              "SELECT count(*) FROM (" + GUEST_CONSENT_ELIGIBLE + " ORDER BY x.id LIMIT :cap) c",
              p);
      case OFFICE_SUBPROCESSING_CONSENT ->
          count(
              "SELECT count(*) FROM (" + OFFICE_CONSENT_ELIGIBLE + " ORDER BY x.id LIMIT :cap) c",
              p);
      default -> 0L;
    };
  }

  /** 기한이 지난 행을 지우고 지운 행 수를 돌려준다. 호출한 쪽 트랜잭션에 합류하고 없으면 새로 연다. */
  @Transactional
  public long execute(String targetType, Instant now) {
    Optional<Params> params = params(targetType, now);
    if (params.isEmpty()) {
      return 0;
    }
    Params p = params.get();
    return switch (targetType) {
      case MARKETING_NOTICE_DELIVERY ->
          update(
              "DELETE FROM consent_notice_delivery WHERE created_at < :cutoff AND status <>"
                  + " 'PENDING'",
              p);
      case TERMS_AGREEMENT_RETAINED ->
          update("DELETE FROM terms_agreement WHERE id IN (" + TERMS_ELIGIBLE + ")", p);
      case OPS_AUDIT_LOG -> purgeOpsAudit(p);
      case GUEST_INTAKE_RECORD ->
          update("DELETE FROM legal_guest_privacy_intake WHERE id IN (" + INTAKE_ELIGIBLE + ")", p);
      case PRIVACY_REQUEST_RECORD -> purgePrivacyRequests(p);
      case SUPPORT_INQUIRY -> purgeInquiries(p);
      case REVIEW_RECORD -> purgeReviews(p);
      case BILLING_RECORD -> purgeBilling(p);
      case TAX_DOCUMENT -> purgeTaxDocuments(p);
      case AUTHORITY_REQUEST ->
          update("DELETE FROM legal_authority_request WHERE id IN (" + AUTHORITY_ELIGIBLE + ")", p);
      case PROVIDER_CONTRACT_COPY -> purgeProviderCopies(p);
      case ENTERPRISE_LEAD -> purgeEnterpriseLeads(p);
      case GUEST_CONSENT_EVIDENCE -> {
        allowEvidencePurge();
        yield update(
            "DELETE FROM guest_privacy_consent_event WHERE id IN ("
                + GUEST_CONSENT_ELIGIBLE
                + " ORDER BY x.id LIMIT :cap)",
            p);
      }
      case OFFICE_SUBPROCESSING_CONSENT -> {
        allowEvidencePurge();
        yield update(
            "DELETE FROM office_subprocessing_consent_event WHERE id IN ("
                + OFFICE_CONSENT_ELIGIBLE
                + " ORDER BY x.id LIMIT :cap)",
            p);
      }
      default -> throw new IllegalArgumentException("처리기가 없는 파기 대상 종류다: " + targetType);
    };
  }

  private void allowEvidencePurge() {
    jdbcClient
        .sql("SELECT set_config('sairo.privacy_evidence_purge', 'on', true)")
        .query(String.class)
        .single();
  }

  /**
   * 문의 행을 잠근 채 같은 조건을 다시 적용해 고른 뒤 상태 이력, 견적, 문의 순으로 지운다. 알림 대기열 행은 문의 삭제와 함께 연쇄 삭제된다. 한 번에 상한 건수까지만
   * 지운다.
   */
  private long purgeEnterpriseLeads(Params p) {
    List<Long> ids = lockDueLeads(LEAD_ELIGIBLE, p);
    if (!ids.isEmpty()) {
      delete("DELETE FROM enterprise_lead_status_history WHERE lead_id IN (:ids)", ids);
      delete("DELETE FROM enterprise_quote WHERE lead_id IN (:ids)", ids);
      delete("DELETE FROM enterprise_lead WHERE id IN (:ids)", ids);
    }
    return ids.size() + anonymizeLinkedEnterpriseLeads(p);
  }

  /**
   * 계약·수락 견적·청구서와 연결된 문의는 식별정보와 자유 입력 메모·계약 번호를 비운다. 연결 키·상태·시각·견적의 구조화된 값과 수락 또는 청구에 쓰인 견적 원문은
   * 보존한다. 백업 복원으로 지운 값이 돌아오면 같은 조건으로 다시 비운다.
   */
  private long anonymizeLinkedEnterpriseLeads(Params p) {
    List<Long> ids = lockDueLeads(LEAD_ANONYMIZE_ELIGIBLE, p);
    if (ids.isEmpty()) {
      return 0;
    }
    jdbcClient
        .sql(
            "UPDATE enterprise_lead SET company_name = '', contact_name = '', contact_phone = '',"
                + " contact_email = '', content = '', closed_note = NULL,"
                + " contract_reference = CASE WHEN contract_reference IS NULL THEN NULL ELSE '' END,"
                + " updated_at = now(),"
                + " version = version + 1 WHERE id IN (:ids)")
        .param("ids", ids)
        .update();
    jdbcClient
        .sql("UPDATE enterprise_lead_status_history SET reason = NULL WHERE lead_id IN (:ids)")
        .param("ids", ids)
        .update();
    jdbcClient
        .sql(
            "UPDATE enterprise_quote q SET service_scope = '', refund_terms = '', payment_method = ''"
                + " WHERE q.lead_id IN (:ids) AND "
                + LEAD_QUOTE_WITHOUT_CONTRACT_EVIDENCE
                + " AND "
                + LEAD_QUOTE_HAS_FREE_TEXT)
        .param("ids", ids)
        .update();
    return ids.size();
  }

  private List<Long> lockDueLeads(String eligible, Params p) {
    List<Long> locked =
        named(eligible + " ORDER BY l.id LIMIT :cap FOR UPDATE OF l SKIP LOCKED", p)
            .query(Long.class)
            .list();
    if (locked.isEmpty()) {
      return locked;
    }
    // Quote changes and lead state changes take the same row lock. Recheck using a fresh statement
    // in case a published quote became visible while the first statement was taking locks.
    return named(eligible + " AND l.id IN (:locked)", p)
        .param("locked", locked)
        .query(Long.class)
        .list();
  }

  private long purgeOpsAudit(Params p) {
    List<String> keys =
        query(
            "DELETE FROM ops_raw_access_grant WHERE executed_at < :cutoff RETURNING"
                + " file_object_key",
            p);
    long deleted = keys.size();
    deleted +=
        update(
            "DELETE FROM ops_approval_request WHERE created_at < :cutoff AND status <> 'PENDING'"
                + " AND NOT EXISTS (SELECT 1 FROM ops_raw_access_grant g WHERE"
                + " g.approval_request_id = ops_approval_request.id)",
            p);
    deleted += update("DELETE FROM ops_audit_log WHERE created_at < :cutoff", p);
    enqueueFiles(OPS_AUDIT_LOG, keys);
    return deleted;
  }

  private long purgePrivacyRequests(Params p) {
    update(
        "DELETE FROM privacy_request_event WHERE privacy_request_id IN ("
            + PRIVACY_REQUEST_ELIGIBLE
            + ")",
        p);
    return update("DELETE FROM privacy_request WHERE id IN (" + PRIVACY_REQUEST_ELIGIBLE + ")", p);
  }

  private long purgeInquiries(Params p) {
    List<String> keys =
        query(
            "DELETE FROM support_inquiry_attachment WHERE inquiry_id IN ("
                + INQUIRY_ELIGIBLE
                + ") RETURNING object_key",
            p);
    long deleted = update("DELETE FROM support_inquiry WHERE id IN (" + INQUIRY_ELIGIBLE + ")", p);
    enqueueFiles(SUPPORT_INQUIRY, keys);
    return deleted;
  }

  private long purgeReviews(Params p) {
    update("DELETE FROM visit_review_dispute WHERE review_id IN (" + REVIEW_ELIGIBLE + ")", p);
    long deleted = update("DELETE FROM visit_review WHERE id IN (" + REVIEW_ELIGIBLE + ")", p);
    deleted +=
        update(
            "DELETE FROM visit_preferred_broker WHERE released_at IS NOT NULL AND released_at <"
                + " :cutoff",
            p);
    deleted += update("DELETE FROM visit_selection_trust_snapshot WHERE created_at < :cutoff", p);
    return deleted;
  }

  private long purgeTaxDocuments(Params p) {
    long deleted =
        update(
            "DELETE FROM tax_document WHERE id IN ("
                + TAX_ELIGIBLE
                + ") AND original_document_id IS NOT NULL",
            p);
    deleted +=
        update(
            "DELETE FROM tax_document WHERE id IN ("
                + TAX_ELIGIBLE
                + ") AND NOT EXISTS (SELECT 1 FROM tax_document a WHERE a.original_document_id ="
                + " tax_document.id)",
            p);
    return deleted;
  }

  private long purgeProviderCopies(Params p) {
    List<String> keys =
        query(
            "DELETE FROM legal_provider_contract_copy WHERE id IN ("
                + PROVIDER_COPY_ELIGIBLE
                + ") RETURNING storage_key",
            p);
    enqueueFiles(PROVIDER_CONTRACT_COPY, keys);
    return keys.size();
  }

  /**
   * 끝난 지 보관 기간이 지난 구독마다 청구 시도, 대사 항목, 환불 신청, 기업도입 견적의 청구서 연결, 청구서, 가격 변경 안내, 구독 해지, 구독 구매 동의, 구독
   * 순서로 지운다. 세금 증빙이 남은 청구서나 처리 중인 환불이 있는 구독은 대상에서 뺀다.
   */
  private long purgeBilling(Params p) {
    List<Long> subscriptions =
        jdbcClient
            .sql(SUBSCRIPTION_ELIGIBLE + " ORDER BY s.id")
            .param("cutoff", p.cutoff())
            .query(Long.class)
            .list();
    if (subscriptions.isEmpty()) {
      return 0;
    }
    List<Long> invoices =
        jdbcClient
            .sql("SELECT id FROM billing_invoice WHERE subscription_id IN (:ids)")
            .param("ids", subscriptions)
            .query(Long.class)
            .list();
    if (!invoices.isEmpty()) {
      delete(
          "DELETE FROM billing_reconciliation_entry WHERE invoice_id IN (:ids) OR"
              + " refund_request_id IN (SELECT id FROM refund_request WHERE invoice_id IN (:ids))",
          invoices);
      delete("DELETE FROM billing_charge_attempt WHERE invoice_id IN (:ids)", invoices);
      delete("DELETE FROM refund_request WHERE invoice_id IN (:ids)", invoices);
      delete(
          "UPDATE enterprise_quote SET billing_invoice_id = NULL WHERE billing_invoice_id IN"
              + " (:ids)",
          invoices);
      delete("DELETE FROM billing_invoice WHERE id IN (:ids)", invoices);
    }
    delete("DELETE FROM pricing_change_notice WHERE subscription_id IN (:ids)", subscriptions);
    delete("DELETE FROM subscription_cancellation WHERE subscription_id IN (:ids)", subscriptions);
    delete(
        "DELETE FROM subscription_purchase_consent WHERE subscription_id IN (:ids)", subscriptions);
    delete("DELETE FROM subscription WHERE id IN (:ids)", subscriptions);
    return subscriptions.size();
  }

  private void delete(String sql, List<Long> ids) {
    jdbcClient.sql(sql).param("ids", ids).update();
  }

  private void enqueueFiles(String targetType, List<String> keys) {
    for (String key : keys) {
      cleanup.enqueue(targetType, RetentionDeletionTargets.GLOBAL_TARGET_ID, key);
    }
  }

  private List<String> query(String sql, Params p) {
    return named(sql, p).query(String.class).list();
  }

  private long count(String sql, Params p) {
    return named(sql, p).query(Long.class).single();
  }

  private long update(String sql, Params p) {
    return named(sql, p).update();
  }

  private JdbcClient.StatementSpec named(String sql, Params p) {
    return jdbcClient
        .sql(sql)
        .param("cutoff", p.cutoff())
        .param("closedCutoff", p.closedCutoff())
        .param("cutoffDate", p.cutoffDate())
        .param("today", p.today())
        .param("cap", p.cap());
  }

  private Optional<Params> params(String targetType, Instant now) {
    String rule = RULE_CODES.get(targetType);
    if (rule == null) {
      return Optional.empty();
    }
    if (EXTENDED.contains(targetType) && !extension.enabled()) {
      return Optional.empty();
    }
    OptionalInt days = ruleLookup.retentionDays(rule);
    if (days.isEmpty()) {
      return Optional.empty();
    }
    Instant cutoff = now.minus(Duration.ofDays(days.getAsInt()));
    OptionalInt closedDays = ruleLookup.retentionDays(LEAD_CLOSED_RULE);
    Timestamp closedCutoff =
        closedDays.isPresent()
            ? Timestamp.from(now.minus(Duration.ofDays(closedDays.getAsInt())))
            : Timestamp.from(Instant.EPOCH);
    return Optional.of(
        new Params(
            Timestamp.from(cutoff),
            closedCutoff,
            Date.valueOf(com.sairo.be.global.support.TimeRules.displayDate(cutoff)),
            RetentionDeletionTargets.today(now),
            extension.maxRowsPerRun()));
  }

  private record Params(
      Timestamp cutoff, Timestamp closedCutoff, Date cutoffDate, Date today, long cap) {}
}
