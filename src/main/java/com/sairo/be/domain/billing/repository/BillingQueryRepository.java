package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements.RevokedOffice;
import com.sairo.be.domain.billing.service.FailureCategories;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class BillingQueryRepository {

  private static final String TRIAL_EVENT_COLUMNS =
      "e.id, e.starts_at, e.ends_at, e.free_end_mode, e.fixed_free_ends_at,"
          + " e.office_created_during, e.first_application_during";

  private static final String PRICE_COLUMNS =
      "id, version, solo_amount, team_first_extra, team_after_four_extra, effective_at, audience";

  private final JdbcClient jdbcClient;

  public BillingQueryRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean renewalStoppedByLateFirstPayment(long subscriptionId) {
    return new LateFirstPayments(jdbcClient).stopsRenewal(subscriptionId);
  }

  public void recordStoppedRenewalIncident(long subscriptionId, Instant now) {
    new LateFirstPayments(jdbcClient).recordIncident(subscriptionId, now);
  }

  public boolean chargeStoppedByUnapprovedOffice(long subscriptionId) {
    return new UnapprovedOfficeCharges(jdbcClient).stops(subscriptionId);
  }

  public void recordOfficeRevocation(long officeId) {
    new UnapprovedOfficeCharges(jdbcClient).recordRevocation(officeId);
  }

  public boolean chargeRefusedByUnapprovedOffice(long subscriptionId) {
    return new UnapprovedOfficeCharges(jdbcClient).refuses(subscriptionId);
  }

  public UnapprovedOfficeCharges.StoppedSubscriptions stoppedByUnapprovedOffice(Instant now) {
    return new UnapprovedOfficeCharges(jdbcClient).stopped(now);
  }

  public Optional<Long> subscriptionIdOfOffice(long officeId) {
    return jdbcClient
        .sql("SELECT id FROM subscription WHERE office_id = :officeId")
        .param("officeId", officeId)
        .query(Long.class)
        .optional();
  }

  public List<RevokedOffice> revokedOffices() {
    return new RevokedOfficeSettlements(jdbcClient).all();
  }

  public Optional<RevokedOffice> revokedOffice(long officeId) {
    return new RevokedOfficeSettlements(jdbcClient).find(officeId);
  }

  public boolean purchaseStoppedByRevocation(long officeId) {
    return new RevokedOfficeSettlements(jdbcClient).isRevoked(officeId);
  }

  public boolean restartsAfterReapproval(long officeId) {
    return new RevokedOfficeSettlements(jdbcClient).restartsAfterReapproval(officeId);
  }

  public boolean cardPredatesResumption(long officeId) {
    return new RevokedOfficeSettlements(jdbcClient).cardPredatesResumption(officeId);
  }

  public boolean cancelledSince(long subscriptionId, Instant attemptedAt, Instant now) {
    return new ApprovalsAfterCancellation(jdbcClient)
        .cancelledSince(subscriptionId, attemptedAt, now);
  }

  public boolean isOfficeClosed(long officeId) {
    return jdbcClient
        .sql("SELECT closed_at IS NOT NULL FROM office WHERE id = :officeId")
        .param("officeId", officeId)
        .query(Boolean.class)
        .single();
  }

  /**
   * 사무소가 종료된 뒤 승인으로 결제된 청구서 가운데 승인 지연 환불 접수가 없는 것이다. 종료 전에 결제된 청구서는 종료 때 잔여기간 환불이 맡으므로 결제 시각이 종료 시각
   * 이후인 것만 본다.
   */
  public List<Long> findLateApprovedInvoicesWithoutRefund() {
    return jdbcClient
        .sql(
            """
            SELECT i.id FROM billing_invoice i
            JOIN office o ON o.id = i.office_id
            WHERE i.status = 'PAID' AND o.closed_at IS NOT NULL AND i.paid_at >= o.closed_at
              AND EXISTS (SELECT 1 FROM billing_charge_attempt a
                          WHERE a.invoice_id = i.id AND a.result = 'SUCCESS')
              AND NOT EXISTS (SELECT 1 FROM refund_request r
                              WHERE r.invoice_id = i.id AND r.reason_code = 'LATE_APPROVAL')
            ORDER BY i.id
            LIMIT 200
            """)
        .query(Long.class)
        .list();
  }

  public int countBillableMembers(long officeId) {
    Integer count =
        jdbcClient
            .sql(
                """
                SELECT count(*) FROM office_membership m
                JOIN app_user u ON u.id = m.user_id
                WHERE m.office_id = :officeId AND m.status = 'APPROVED'
                  AND u.account_status = 'ACTIVE'
                """)
            .param("officeId", officeId)
            .query(Integer.class)
            .single();
    return count;
  }

  public Optional<PriceScheduleRow> findStandardPriceAt(Instant at) {
    return jdbcClient
        .sql(
            "SELECT "
                + PRICE_COLUMNS
                + " FROM price_schedule WHERE audience = 'STANDARD' AND status = 'ACTIVE'"
                + " AND effective_at <= :at ORDER BY effective_at DESC LIMIT 1")
        .param("at", Timestamp.from(at))
        .query(BillingQueryRepository::mapPrice)
        .optional();
  }

  /** 예약된 버전까지 포함해 기준 시각에 적용될 표준 요금표다. 시행 처리 전인 새 버전도 안내 대상이 된다. */
  public Optional<PriceScheduleRow> findStandardPriceIncludingScheduledAt(Instant at) {
    return jdbcClient
        .sql(
            "SELECT "
                + PRICE_COLUMNS
                + " FROM price_schedule WHERE audience = 'STANDARD'"
                + " AND status IN ('SCHEDULED','ACTIVE') AND effective_at <= :at"
                + " ORDER BY effective_at DESC LIMIT 1")
        .param("at", Timestamp.from(at))
        .query(BillingQueryRepository::mapPrice)
        .optional();
  }

  /** 취소한 시작 고객 합의라도 그 취소로 만든 가격 변경 안내가 적용되기 전이면 합의 가격을 계속 쓴다. 안내 없이 바로 표준 가격으로 바뀌지 않게 하려는 것이다. */
  public Optional<ApprovedAgreementRow> findRevokedAgreementStillPriced(long officeId, Instant at) {
    return jdbcClient
        .sql(
            """
            SELECT a.id, a.price_schedule_id, a.price_starts_at, a.price_ends_at
            FROM billing_start_customer_agreement a
            WHERE a.office_id = :officeId AND a.status = 'REVOKED'
              AND a.price_starts_at <= :at AND a.price_ends_at > :at
              AND EXISTS (SELECT 1 FROM pricing_change_notice n
                          WHERE n.office_id = a.office_id
                            AND n.from_price_schedule_id = a.price_schedule_id
                            AND n.applies_from_period_start > :at)
            ORDER BY a.revoked_at DESC LIMIT 1
            """)
        .param("officeId", officeId)
        .param("at", Timestamp.from(at))
        .query(
            (rs, n) ->
                new ApprovedAgreementRow(
                    rs.getLong("id"),
                    rs.getLong("price_schedule_id"),
                    rs.getTimestamp("price_starts_at").toInstant(),
                    rs.getTimestamp("price_ends_at").toInstant()))
        .optional();
  }

  public Optional<PriceScheduleRow> findPriceById(long id) {
    return jdbcClient
        .sql("SELECT " + PRICE_COLUMNS + " FROM price_schedule WHERE id = :id")
        .param("id", id)
        .query(BillingQueryRepository::mapPrice)
        .optional();
  }

  public Optional<ApprovedAgreementRow> findApprovedAgreement(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT id, price_schedule_id, price_starts_at, price_ends_at
            FROM billing_start_customer_agreement
            WHERE office_id = :officeId AND status = 'APPROVED'
            """)
        .param("officeId", officeId)
        .query(
            (rs, n) ->
                new ApprovedAgreementRow(
                    rs.getLong("id"),
                    rs.getLong("price_schedule_id"),
                    rs.getTimestamp("price_starts_at").toInstant(),
                    rs.getTimestamp("price_ends_at").toInstant()))
        .optional();
  }

  public Optional<TrialEventDetail> findActiveTrialEventAt(String audience, Instant at) {
    return jdbcClient
        .sql(
            "SELECT "
                + TRIAL_EVENT_COLUMNS
                + " FROM trial_event e WHERE e.audience = :audience AND e.status = 'ACTIVE'"
                + " AND e.starts_at <= :at AND e.ends_at > :at ORDER BY e.starts_at DESC LIMIT 1")
        .param("audience", audience)
        .param("at", Timestamp.from(at))
        .query(BillingQueryRepository::mapTrialEvent)
        .optional();
  }

  public Optional<StartCustomerEventRow> findStartCustomerEventFor(long officeId) {
    return jdbcClient
        .sql(
            "SELECT "
                + TRIAL_EVENT_COLUMNS
                + ", a.approved_at FROM billing_start_customer_agreement a"
                + " JOIN trial_event e ON e.id = a.trial_event_id"
                + " WHERE a.office_id = :officeId AND a.status = 'APPROVED'"
                + " AND e.audience = 'START_CUSTOMER' AND e.status = 'ACTIVE'"
                + " AND a.approved_at >= e.starts_at AND a.approved_at < e.ends_at")
        .param("officeId", officeId)
        .query(
            (rs, n) ->
                new StartCustomerEventRow(
                    mapTrialEvent(rs, n), rs.getTimestamp("approved_at").toInstant()))
        .optional();
  }

  public Optional<Long> findInvoiceSubscriptionId(long invoiceId) {
    return jdbcClient
        .sql("SELECT subscription_id FROM billing_invoice WHERE id = :id")
        .param("id", invoiceId)
        .query(Long.class)
        .optional();
  }

  public Optional<Long> findRegistrationIdByOffice(long officeId) {
    return jdbcClient
        .sql(
            "SELECT id FROM office_registration WHERE resulting_office_id = :officeId"
                + " ORDER BY id DESC LIMIT 1")
        .param("officeId", officeId)
        .query(Long.class)
        .optional();
  }

  public boolean officeExists(long officeId) {
    return jdbcClient
            .sql("SELECT count(*) FROM office WHERE id = :id")
            .param("id", officeId)
            .query(Integer.class)
            .single()
        > 0;
  }

  public boolean userExists(long userId) {
    return jdbcClient
            .sql("SELECT count(*) FROM app_user WHERE id = :id")
            .param("id", userId)
            .query(Integer.class)
            .single()
        > 0;
  }

  /** 활성 운영자가 해당 역할을 가졌는지다. 보관권한 발급이 개인정보담당 역할을 매 요청마다 DB로 다시 확인한다. */
  public boolean isActiveOperatorWithRole(long operatorId, String role) {
    return jdbcClient
            .sql(
                "SELECT count(*) FROM operator_account a JOIN operator_role_assignment r ON"
                    + " r.operator_account_id = a.id WHERE a.id = :id AND a.status = 'ACTIVE' AND"
                    + " r.role = :role")
            .param("id", operatorId)
            .param("role", role)
            .query(Long.class)
            .single()
        > 0;
  }

  public void insertOperatorAudit(
      long operatorId,
      String actionType,
      String targetType,
      long targetId,
      String detail,
      java.time.Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO ops_audit_log (operator_account_id, action_type, target_type, target_id,"
                + " detail, created_at) VALUES (:operator, :action, :targetType, :targetId,"
                + " :detail, :now)")
        .param("operator", operatorId)
        .param("action", actionType)
        .param("targetType", targetType)
        .param("targetId", targetId)
        .param("detail", detail)
        .param("now", java.sql.Timestamp.from(now))
        .update();
  }

  public Optional<Long> findLatestMembershipId(long userId, long officeId) {
    return jdbcClient
        .sql(
            "SELECT id FROM office_membership WHERE user_id = :userId AND office_id = :officeId"
                + " ORDER BY id DESC LIMIT 1")
        .param("userId", userId)
        .param("officeId", officeId)
        .query(Long.class)
        .optional();
  }

  /** 사무소 인증이 운영자에 의해 회수됐는지다. 회수된 사무소의 반환권한은 지원 접수 경로만 쓴다. */
  public boolean isOfficeRegistrationRevoked(long officeId) {
    return jdbcClient
            .sql(
                "SELECT count(*) FROM office_registration WHERE resulting_office_id = :officeId"
                    + " AND status = 'REVOKED'")
            .param("officeId", officeId)
            .query(Long.class)
            .single()
        > 0;
  }

  public Optional<Integer> findPublishedSupplierVersion() {
    return jdbcClient
        .sql(
            "SELECT version_no FROM company_service_info WHERE published_at IS NOT NULL"
                + " ORDER BY version_no DESC LIMIT 1")
        .query(Integer.class)
        .optional();
  }

  public int countInvoices(long subscriptionId) {
    Integer count =
        jdbcClient
            .sql("SELECT count(*) FROM billing_invoice WHERE subscription_id = :id")
            .param("id", subscriptionId)
            .query(Integer.class)
            .single();
    return count;
  }

  public boolean hasLaunchTrialEntitlement(long subscriptionId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_launch_trial_entitlement"
                + " WHERE subscription_id = :subscription)")
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasSignedLegacyTrialPurchase(long subscriptionId) {
    return jdbcClient
        .sql(
            """
            SELECT COALESCE((
              SELECT c.agreed AND NOT EXISTS (
                  SELECT FROM billing_flat_rate_paid_consent fp WHERE fp.purchase_consent_id = c.id)
                AND NOT EXISTS (
                  SELECT FROM promotion_grant pg WHERE pg.subscription_id = c.subscription_id)
              FROM subscription_purchase_consent c
              WHERE c.subscription_id = :subscription
              ORDER BY c.id DESC
              LIMIT 1
            ), false)
            """)
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasLaunchRefundClosure(long officeId, long subscriptionId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM billing_launch_paid_promotion_refund_closure
                WHERE office_id = :office AND subscription_id = :subscription)
            """)
        .param("office", officeId)
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasFlatRateContract(long officeId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_flat_rate_contract c WHERE c.office_id = :office"
                + " AND NOT billing_launch_paid_promotion_withdrawn(c.id)"
                + " AND NOT billing_launch_paid_promotion_refund_closed(c.id))")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean latestConsentIsFlatRatePaid(long subscriptionId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM subscription_purchase_consent c
                 WHERE c.id = (SELECT max(x.id) FROM subscription_purchase_consent x
                                WHERE x.subscription_id = :subscription)
                   AND c.agreed
                   AND EXISTS (SELECT 1 FROM billing_flat_rate_paid_consent p
                                WHERE p.purchase_consent_id = c.id
                                  AND billing_flat_rate_ack_applies(p.id)))
            """)
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasFlatRatePaidConsent(long officeId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_flat_rate_paid_consent pc WHERE pc.office_id ="
                + " :office AND NOT billing_launch_paid_promotion_withdrawn(pc.contract_id)"
                + " AND NOT billing_launch_paid_promotion_refund_closed(pc.contract_id)"
                + " AND billing_flat_rate_ack_applies(pc.id))")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  /**
   * 철회된 출시 유료 프로모션 계약에 묶인 구매 동의인지 본다. 철회 기록 자체가 그 동의를 무효로 만들므로, 고객 명의의 철회 행이 없어도(운영자 철회) 다른 결제 경로에서
   * 다시 쓰이지 않는다.
   */
  public boolean isConsentOfWithdrawnContract(Long purchaseConsentId) {
    if (purchaseConsentId == null) {
      return false;
    }
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_flat_rate_paid_consent pc WHERE"
                + " pc.purchase_consent_id = :consent"
                + " AND billing_launch_paid_promotion_withdrawn(pc.contract_id))")
        .param("consent", purchaseConsentId)
        .query(Boolean.class)
        .single();
  }

  public boolean isPaidConsentForContract(Long purchaseConsentId, UUID contractId) {
    if (purchaseConsentId == null) {
      return false;
    }
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT FROM billing_flat_rate_paid_consent p
                WHERE p.purchase_consent_id = :consent AND p.contract_id = :contract
                  AND billing_flat_rate_ack_applies(p.id))
            """)
        .param("consent", purchaseConsentId)
        .param("contract", contractId)
        .query(Boolean.class)
        .single();
  }

  // 대사 시 요청 본문이 없어도 청구서에 연결한 원계약을 확인한다.
  public boolean firstGeneralPayment(long invoiceId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM billing_invoice i
                  JOIN billing_flat_rate_paid_consent pc ON pc.purchase_consent_id = i.purchase_consent_id
                       AND pc.office_id = i.office_id
                  JOIN billing_flat_rate_contract c ON c.id = pc.contract_id AND c.office_id = i.office_id
                 WHERE i.id = :invoice AND i.invoice_kind = 'SUBSCRIPTION'
                   AND c.kind = 'GENERAL_FIRST_PAID' AND c.monthly_amount_won = i.amount
                   AND i.paid_at IS NULL
                   AND NOT EXISTS (
                       SELECT 1 FROM billing_invoice prior
                        WHERE prior.subscription_id = i.subscription_id
                          AND prior.invoice_kind = 'SUBSCRIPTION' AND prior.id <> i.id
                          AND prior.paid_at IS NOT NULL))
            """)
        .param("invoice", invoiceId)
        .query(Boolean.class)
        .single();
  }

  public boolean isFlatRatePaidConsent(Long purchaseConsentId) {
    if (purchaseConsentId == null) {
      return false;
    }
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_flat_rate_paid_consent WHERE purchase_consent_id"
                + " = :consent)")
        .param("consent", purchaseConsentId)
        .query(Boolean.class)
        .single();
  }

  public boolean flatRateChargeOpen(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM billing_flat_rate_contract c
                 WHERE c.office_id = :office
                   AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                   AND NOT billing_launch_paid_promotion_refund_closed(c.id)
                   AND (c.kind = 'LAUNCH_TRIAL_CONTINUATION'
                        OR (c.kind = 'GENERAL_FIRST_PAID'
                            AND billing_general_first_paid_open(c.office_id))
                        OR (c.kind = 'LAUNCH_PAID_PROMOTION'
                            AND billing_launch_paid_promotion_open(c.office_id))))
            """)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean cardRegisteredAfterLatestPaidConsent(java.util.UUID contractId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM billing_flat_rate_contract c
                  JOIN billing_customer bc ON bc.office_id = c.office_id
                 WHERE c.id = :contract
                   AND bc.billing_key_registered_at >
                       (SELECT max(pc.recorded_at) FROM billing_flat_rate_paid_consent pc
                         WHERE pc.contract_id = c.id))
            """)
        .param("contract", contractId)
        .query(Boolean.class)
        .single();
  }

  public boolean flatRatePaidConsentChargeable(long purchaseConsentId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM billing_flat_rate_paid_consent pc
                  JOIN billing_flat_rate_contract c ON c.id = pc.contract_id
                  JOIN billing_customer bc ON bc.office_id = pc.office_id
                 WHERE pc.purchase_consent_id = :consent
                   AND billing_flat_rate_ack_applies(pc.id)
                   AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                   AND NOT billing_launch_paid_promotion_refund_closed(c.id)
                   AND bc.billing_key_encrypted IS NOT NULL
                   AND bc.billing_key_pg_environment = pc.billing_key_environment
                   AND (c.kind = 'LAUNCH_TRIAL_CONTINUATION'
                        OR (c.kind = 'GENERAL_FIRST_PAID'
                            AND billing_general_first_paid_open(c.office_id))
                        OR (c.kind = 'LAUNCH_PAID_PROMOTION'
                            AND billing_launch_paid_promotion_open(c.office_id))))
            """)
        .param("consent", purchaseConsentId)
        .query(Boolean.class)
        .single();
  }

  public Optional<FlatRateTerms> findFlatRateTerms(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT id, kind, plan_code, price_revision, member_limit, monthly_amount_won,
                   vat_amount_won, vat_rate_bp, terms_version
              FROM billing_flat_rate_contract
             WHERE office_id = :office AND NOT billing_launch_paid_promotion_withdrawn(id)
               AND NOT billing_launch_paid_promotion_refund_closed(id)
             ORDER BY (kind = 'LAUNCH_TRIAL_CONTINUATION') DESC, id LIMIT 1
            """)
        .param("office", officeId)
        .query(
            (rs, row) ->
                new FlatRateTerms(
                    rs.getObject("id", UUID.class),
                    rs.getString("kind"),
                    rs.getString("plan_code"),
                    rs.getInt("price_revision"),
                    rs.getInt("member_limit"),
                    rs.getLong("monthly_amount_won"),
                    rs.getLong("vat_amount_won"),
                    rs.getInt("vat_rate_bp"),
                    rs.getString("terms_version")))
        .optional();
  }

  /** 출시 유료 프로모션 계약의 첫 할인 결제 조건과, 첫 결제 성공 뒤 기록된 무료 기간 끝이다. */
  public Optional<LaunchPaidPromotionTerms> findLaunchPaidPromotionTerms(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT c.id, c.promotion_discount_percent, c.promotion_first_amount_won,
                   c.promotion_first_vat_amount_won, c.promotion_free_months,
                   b.free_period_ends_at
              FROM billing_flat_rate_contract c
              LEFT JOIN billing_launch_paid_promotion_benefit b ON b.contract_id = c.id
             WHERE c.office_id = :office AND c.kind = 'LAUNCH_PAID_PROMOTION'
               AND NOT billing_launch_paid_promotion_withdrawn(c.id)
               AND NOT billing_launch_paid_promotion_refund_closed(c.id)
            """)
        .param("office", officeId)
        .query(
            (rs, row) -> {
              java.sql.Timestamp freeEnd = rs.getTimestamp("free_period_ends_at");
              return new LaunchPaidPromotionTerms(
                  rs.getObject("id", UUID.class),
                  rs.getInt("promotion_discount_percent"),
                  rs.getLong("promotion_first_amount_won"),
                  rs.getLong("promotion_first_vat_amount_won"),
                  rs.getInt("promotion_free_months"),
                  freeEnd == null ? null : freeEnd.toInstant());
            })
        .optional();
  }

  public static final String LAUNCH_RENEWAL_STATEMENT_PREFIX = "최초 정상 월 구독료 전환 동의.";

  public List<LaunchRenewalNotice> launchRenewalNotices(Instant now, Instant until) {
    return jdbcClient
        .sql(
            """
            SELECT b.subscription_id, b.office_id, b.free_period_ends_at, b.normal_monthly_amount_won
              FROM billing_launch_paid_promotion_benefit b
              JOIN subscription s ON s.id = b.subscription_id AND s.office_id = b.office_id
             WHERE s.status = 'ACTIVE' AND s.current_period_end = b.free_period_ends_at
               AND b.free_period_ends_at > :now AND b.free_period_ends_at <= :until
            """)
        .param("now", java.sql.Timestamp.from(now))
        .param("until", java.sql.Timestamp.from(until))
        .query(
            (rs, row) ->
                new LaunchRenewalNotice(
                    rs.getLong(1), rs.getLong(2), rs.getTimestamp(3).toInstant(), rs.getLong(4)))
        .list();
  }

  public record LaunchRenewalNotice(
      long subscriptionId, long officeId, Instant effectiveAt, long monthlyAmountWon) {}

  public static boolean hasLaunchRenewalConsent(JdbcClient jdbc, UUID contractId) {
    return hasLaunchRenewalConsent(jdbc, contractId, null, null);
  }

  public static boolean hasUnsettledLaunchRenewalConsent(JdbcClient jdbc, UUID contractId) {
    return hasLaunchRenewalConsent(jdbc, contractId)
        && Boolean.TRUE.equals(
            jdbc.sql(
                    """
                    SELECT NOT EXISTS (
                        SELECT FROM billing_launch_paid_promotion_benefit b
                        JOIN billing_invoice i ON i.subscription_id = b.subscription_id
                         WHERE b.contract_id = :contract
                           AND i.invoice_kind = 'SUBSCRIPTION'
                           AND i.billing_period_start >= b.free_period_ends_at
                           AND i.status IN ('PAID', 'PARTIALLY_REFUNDED', 'FULLY_REFUNDED'))
                    """)
                .param("contract", contractId)
                .query(Boolean.class)
                .single());
  }

  private static boolean hasLaunchRenewalConsent(
      JdbcClient jdbc, UUID contractId, Long invoiceConsentId, Instant issuedAt) {
    // 발행 전에는 철회를 포함한 최신 구매 동의를 보고, 발행 후에는 청구서에 고정한 전환 동의를 확인한다.
    return Boolean.TRUE.equals(
        jdbc.sql(
                """
                SELECT EXISTS (
                    SELECT FROM billing_launch_paid_promotion_benefit b
                    JOIN billing_flat_rate_paid_consent c
                      ON c.contract_id = b.contract_id AND c.office_id = b.office_id
                    JOIN billing_customer card ON card.office_id = c.office_id
                    JOIN office_membership m
                      ON m.id = c.consented_by_membership_id AND m.office_id = c.office_id
                    WHERE b.contract_id = :contract
                      AND m.user_id = c.consented_by_user_id
                      AND m.role = 'OWNER' AND m.status = 'APPROVED'
                      AND card.billing_key_encrypted IS NOT NULL
                      AND card.billing_key_pg_environment = c.billing_key_environment
                      AND (c.recorded_at >= card.billing_key_registered_at
                           OR card.billing_key_registered_at > CAST(:issuedAt AS timestamptz))
                      AND (
                        c.purchase_consent_id = CAST(:invoiceConsent AS bigint)
                        OR (CAST(:invoiceConsent AS bigint) IS NULL
                            AND (SELECT x.agreed AND x.id = c.purchase_consent_id
                                   FROM subscription_purchase_consent x
                                  WHERE x.subscription_id = b.subscription_id
                                  ORDER BY x.id DESC LIMIT 1)))
                      AND NOT EXISTS (
                          SELECT FROM subscription_purchase_consent withdrawn
                           WHERE withdrawn.subscription_id = b.subscription_id
                             AND withdrawn.id > c.purchase_consent_id
                             AND NOT withdrawn.agreed)
                      AND c.recorded_at >= b.free_period_ends_at - INTERVAL '720 hours'
                      AND c.recorded_at < b.free_period_ends_at
                      AND c.statement_version IN ('FLAT_RATE_PAID_RECONSENT_V1', 'LAUNCH_RENEWAL_CONSENT_V2')
                      AND starts_with(c.statement_text, :statementPrefix))
                """)
            .param("contract", contractId)
            .param("statementPrefix", LAUNCH_RENEWAL_STATEMENT_PREFIX)
            .param("invoiceConsent", invoiceConsentId)
            .param(
                "issuedAt",
                issuedAt == null ? null : java.sql.Timestamp.from(issuedAt),
                java.sql.Types.TIMESTAMP)
            .query(Boolean.class)
            .single());
  }

  public boolean launchRenewalConsentMissing(long officeId, Instant periodStart) {
    return findUnsettledLaunchRenewal(officeId, periodStart)
        .filter(terms -> !hasLaunchRenewalConsent(jdbcClient, terms.contractId()))
        .isPresent();
  }

  public boolean launchRenewalUnsettled(long officeId, Instant periodStart) {
    return findUnsettledLaunchRenewal(officeId, periodStart).isPresent();
  }

  private static final String NOT_ON_THE_AGREED_DAY =
      """
      extract(day FROM CAST(%1$s AS timestamptz) AT TIME ZONE 'Asia/Seoul') <> least(
          extract(day FROM b.paid_period_starts_at AT TIME ZONE 'Asia/Seoul'),
          extract(day FROM date_trunc('month', CAST(%1$s AS timestamptz) AT TIME ZONE 'Asia/Seoul')
                           + interval '1 month -1 day'))
      """;

  public Optional<Integer> agreedBillingDay(Long purchaseConsentId) {
    return jdbcClient
        .sql(
            """
            SELECT CAST(extract(day FROM b.paid_period_starts_at AT TIME ZONE 'Asia/Seoul') AS int)
              FROM billing_flat_rate_paid_consent c
              JOIN billing_launch_paid_promotion_benefit b ON b.contract_id = c.contract_id
             WHERE c.purchase_consent_id = :consent
               AND c.statement_version = 'LAUNCH_RENEWAL_CONSENT_V2'
            """)
        .param("consent", purchaseConsentId)
        .query(Integer.class)
        .optional();
  }

  public boolean consentNamesAnotherBillingDay(Long purchaseConsentId, Instant anchor) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT FROM billing_flat_rate_paid_consent c
                JOIN billing_launch_paid_promotion_benefit b ON b.contract_id = c.contract_id
                 WHERE c.purchase_consent_id = :consent
                   AND c.statement_version = 'LAUNCH_RENEWAL_CONSENT_V2'
                   AND %s)
            """
                .formatted(NOT_ON_THE_AGREED_DAY.formatted(":anchor")))
        .param("consent", purchaseConsentId)
        .param("anchor", java.sql.Timestamp.from(anchor))
        .query(Boolean.class)
        .single();
  }

  public static boolean repaymentNeedsNewConsent(
      JdbcClient jdbc, long subscriptionId, Instant now) {
    return Boolean.TRUE.equals(
            jdbc.sql(
                    """
                SELECT EXISTS (
                    SELECT FROM subscription s
                    JOIN billing_launch_paid_promotion_benefit b ON b.subscription_id = s.id
                    JOIN billing_flat_rate_paid_consent c ON c.contract_id = b.contract_id
                     WHERE s.id = :subscription
                       AND s.status IN ('PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED')
                       AND s.current_period_end < :now
                       AND c.purchase_consent_id = (
                           SELECT max(x.id) FROM subscription_purchase_consent x
                            WHERE x.subscription_id = s.id)
                       AND c.statement_version = 'LAUNCH_RENEWAL_CONSENT_V2'
                       AND %s
                       AND NOT EXISTS (
                           SELECT FROM billing_invoice i
                            WHERE i.subscription_id = s.id
                              AND (i.status IN ('PROCESSING', 'VERIFYING')
                                   OR (i.status IN ('UNBILLED', 'FAILED')
                                       AND NOT (i.billing_period_start > s.current_period_end
                                                AND %s
                                                AND EXISTS (
                                                    SELECT FROM billing_flat_rate_paid_consent ic
                                                     WHERE ic.purchase_consent_id
                                                           = i.purchase_consent_id
                                                       AND ic.contract_id = b.contract_id
                                                       AND ic.statement_version
                                                           = 'LAUNCH_RENEWAL_CONSENT_V2')))))
                       AND EXISTS (
                           SELECT FROM billing_invoice i
                            WHERE i.subscription_id = s.id
                              AND i.invoice_kind = 'SUBSCRIPTION'
                              AND i.billing_period_start >= b.free_period_ends_at
                              AND i.status IN ('PAID', 'PARTIALLY_REFUNDED', 'FULLY_REFUNDED')))
                """
                        .formatted(
                            NOT_ON_THE_AGREED_DAY.formatted(":now"),
                            NOT_ON_THE_AGREED_DAY.formatted("i.billing_period_start")))
                .param("subscription", subscriptionId)
                .param("now", java.sql.Timestamp.from(now))
                .query(Boolean.class)
                .single())
        && !new HeldChargeOrders(jdbc).onSubscription(subscriptionId);
  }

  public boolean repaymentNeedsNewConsent(long subscriptionId, Instant now) {
    return repaymentNeedsNewConsent(jdbcClient, subscriptionId, now);
  }

  public Optional<Instant> launchPaidPromotionFirstPaymentDeadline(java.util.UUID contractId) {
    return jdbcClient
        .sql("SELECT billing_launch_paid_promotion_first_payment_deadline(:contract) AS deadline")
        .param("contract", contractId)
        .query((row, n) -> Optional.ofNullable(row.getTimestamp("deadline")))
        .single()
        .map(java.sql.Timestamp::toInstant);
  }

  public boolean launchRenewalInvoiceProofMissing(
      long officeId, Instant periodStart, Long purchaseConsentId, Instant issuedAt) {
    return findUnsettledLaunchRenewal(officeId, periodStart)
        .filter(
            terms ->
                purchaseConsentId == null
                    || !hasLaunchRenewalConsent(
                        jdbcClient, terms.contractId(), purchaseConsentId, issuedAt))
        .isPresent();
  }

  private Optional<LaunchPaidPromotionTerms> findUnsettledLaunchRenewal(
      long officeId, Instant periodStart) {
    return findLaunchPaidPromotionTerms(officeId)
        .filter(LaunchPaidPromotionTerms::benefitRecorded)
        .filter(terms -> !periodStart.isBefore(terms.freePeriodEndsAt()))
        .filter(
            terms ->
                !Boolean.TRUE.equals(
                    jdbcClient
                        .sql(
                            """
                            SELECT EXISTS (
                                SELECT FROM billing_invoice i
                                JOIN billing_launch_paid_promotion_benefit b
                                  ON b.subscription_id = i.subscription_id
                                WHERE b.contract_id = :contract AND i.office_id = :office
                                  AND i.invoice_kind = 'SUBSCRIPTION'
                                  AND i.billing_period_start >= b.free_period_ends_at
                                  AND i.billing_period_start < :periodStart
                                  AND i.status IN ('PAID', 'PARTIALLY_REFUNDED', 'FULLY_REFUNDED'))
                            """)
                        .param("contract", terms.contractId())
                        .param("office", officeId)
                        .param("periodStart", java.sql.Timestamp.from(periodStart))
                        .query(Boolean.class)
                        .single()));
  }

  /** 출시 유료 프로모션을 신청하고 첫 할인 결제 기한 안에서 결제를 기다리는 사무소인지 본다. */
  public boolean awaitsLaunchPaidPromotionFirstPayment(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT FROM billing_flat_rate_contract c
                 WHERE c.office_id = :office AND c.kind = 'LAUNCH_PAID_PROMOTION'
                   AND NOT billing_launch_paid_promotion_withdrawn(c.id)
                   AND NOT billing_launch_paid_promotion_refund_closed(c.id)
                   AND NOT EXISTS (
                       SELECT FROM billing_launch_paid_promotion_benefit b
                        WHERE b.contract_id = c.id))
               AND billing_launch_paid_promotion_open(:office)
            """)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  /**
   * 아직 신청하지 않았지만 지금 효력 있는 출시 유료 프로모션의 신청 기간 안이고 정원이 남았으며 신청 자격이 있는 사무소인지 본다. 결제 개방이 늦어져도 신청 기간 동안은
   * 첫 결제 대기를 끝내지 않기 위해 쓴다.
   */
  public boolean launchPaidPromotionApplicable(long officeId, Instant now) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT FROM (SELECT DISTINCT program_code
                               FROM billing_launch_paid_promotion_policy_revision
                              WHERE approved_at IS NOT NULL) program
                  JOIN billing_launch_paid_promotion_policy_revision p
                    ON p.id = billing_launch_paid_promotion_effective_revision(program.program_code, :now)
                 WHERE p.action IN ('SCHEDULE', 'REVISE', 'RESUME', 'EXTEND')
                   AND :now < p.application_ends_at
                   AND (p.capacity IS NULL OR p.capacity > (
                        SELECT count(*) FROM billing_launch_paid_promotion_claim x
                         WHERE x.program_code = p.program_code
                           AND NOT billing_launch_paid_promotion_withdrawn(x.contract_id)))
                   AND billing_launch_paid_promotion_office_eligible(
                           :office, p.exclude_special_targets, :now))
            """)
        .param("office", officeId)
        .param("now", Timestamp.from(now))
        .query(Boolean.class)
        .single();
  }

  public record LaunchPaidPromotionTerms(
      UUID contractId,
      int discountPercent,
      long firstPaymentAmountWon,
      long firstPaymentVatAmountWon,
      int freeMonths,
      Instant freePeriodEndsAt) {

    public boolean benefitRecorded() {
      return freePeriodEndsAt != null;
    }
  }

  public record FlatRateTerms(
      UUID contractId,
      String kind,
      String planCode,
      int priceRevision,
      int memberLimit,
      long monthlyAmountWon,
      long vatAmountWon,
      int vatRateBp,
      String termsVersion) {}

  public Optional<TrialEventRow> findActiveGeneralTrialEvent(Instant now) {
    return jdbcClient
        .sql(
            """
            SELECT id, ends_at, free_end_mode, fixed_free_ends_at FROM trial_event
            WHERE audience = 'GENERAL' AND status = 'ACTIVE'
              AND starts_at <= :now AND ends_at > :now
            ORDER BY starts_at DESC LIMIT 1
            """)
        .param("now", Timestamp.from(now))
        .query(
            (rs, n) ->
                new TrialEventRow(
                    rs.getLong("id"),
                    rs.getTimestamp("ends_at").toInstant(),
                    rs.getString("free_end_mode"),
                    rs.getTimestamp("fixed_free_ends_at") == null
                        ? null
                        : rs.getTimestamp("fixed_free_ends_at").toInstant()))
        .optional();
  }

  public int countPendingPriceChangeNotices(long officeId) {
    Integer count =
        jdbcClient
            .sql(
                "SELECT count(*) FROM pricing_change_notice WHERE office_id = :officeId"
                    + " AND decision = 'PENDING'")
            .param("officeId", officeId)
            .query(Integer.class)
            .single();
    return count;
  }

  public long outstandingAmount(long officeId) {
    Long sum =
        jdbcClient
            .sql(
                "SELECT COALESCE(sum(amount), 0) FROM billing_invoice WHERE office_id = :officeId"
                    + " AND status IN ('UNBILLED','PROCESSING','VERIFYING','FAILED')")
            .param("officeId", officeId)
            .query(Long.class)
            .single();
    return sum;
  }

  public static final String OVERDUE_STATE =
      """
      SELECT CASE
               WHEN s.status NOT IN ('PAST_DUE_RESTRICTED', 'ENDED') THEN 'UNDETERMINED'
               WHEN EXISTS (
                        SELECT 1 FROM billing_invoice i
                         WHERE i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
                           AND i.status IN ('PROCESSING', 'VERIFYING'))
                 THEN 'UNDETERMINED'
               WHEN EXISTS (
                        SELECT 1 FROM billing_invoice i
                          JOIN billing_charge_attempt a ON a.invoice_id = i.id
                         WHERE i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
                           AND a.result <> 'SUCCESS'
                           AND (a.result = 'VERIFYING'
                                OR (a.result = 'FAILED' AND i.status IN ('FAILED', 'CANCELLED')
                                    AND COALESCE(a.failure_reason, '') NOT IN (:closed))))
                 THEN 'UNDETERMINED'
               WHEN EXISTS (
                        SELECT 1 FROM billing_invoice i
                          JOIN billing_charge_attempt a ON a.invoice_id = i.id
                         WHERE i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
                           AND a.result <> 'SUCCESS')
                    AND EXISTS (
                        SELECT 1 FROM billing_reconciliation_entry e
                         WHERE e.status = 'PG_ONLY' AND e.resolved_at IS NULL
                           AND e.refund_request_id IS NULL
                           AND e.pg_order_id = ANY (ARRAY(
                               SELECT a.pg_order_id FROM billing_invoice i
                                 JOIN billing_charge_attempt a ON a.invoice_id = i.id
                                WHERE i.subscription_id = s.id
                                  AND i.invoice_kind = 'SUBSCRIPTION'
                                  AND a.result <> 'SUCCESS')))
                 THEN 'UNDETERMINED'
               WHEN EXISTS (
                        SELECT 1 FROM billing_invoice i
                         WHERE i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
                           AND i.amount > 0 AND i.status IN ('UNBILLED', 'FAILED')
                           AND i.due_at <= :now)
                 THEN 'UNPAID'
               WHEN s.status = 'ENDED' THEN 'ENDED'
               ELSE 'UNDETERMINED'
             END
        FROM subscription s
       WHERE s.office_id = :officeId
      """;

  public String overdueState(long officeId, Instant now) {
    jdbcClient
        .sql("SELECT set_config('statement_timeout', '1000', true)")
        .query(String.class)
        .single();
    return jdbcClient
        .sql(OVERDUE_STATE)
        .param("officeId", officeId)
        .param("now", Timestamp.from(now))
        .param("closed", FailureCategories.closedUnpaidCodes())
        .query(String.class)
        .optional()
        .orElse("UNDETERMINED");
  }

  public boolean hasInProgressPayment(long officeId) {
    return hasInProgressInvoice(officeId) || new HeldChargeOrders(jdbcClient).onOffice(officeId);
  }

  public boolean hasInProgressInvoice(long officeId) {
    Integer count =
        jdbcClient
            .sql(
                "SELECT count(*) FROM billing_invoice WHERE office_id = :officeId"
                    + " AND status IN ('PROCESSING','VERIFYING')")
            .param("officeId", officeId)
            .query(Integer.class)
            .single();
    return count > 0;
  }

  public Optional<LatestInvoiceRow> findLatestInvoice(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT i.id, i.status, i.next_retry_at,
                   (SELECT a.failure_category FROM billing_charge_attempt a
                    WHERE a.invoice_id = i.id
                      AND a.failure_reason IS DISTINCT FROM CAST(:notSent AS text)
                    ORDER BY a.attempt_no DESC LIMIT 1) AS failure_category
            FROM billing_invoice i
            WHERE i.office_id = :officeId
            ORDER BY i.billing_period_end DESC, i.id DESC LIMIT 1
            """)
        .param("officeId", officeId)
        .param("notSent", FailureCategories.NOT_SENT)
        .query(
            (rs, n) ->
                new LatestInvoiceRow(
                    rs.getLong("id"),
                    rs.getString("status"),
                    rs.getTimestamp("next_retry_at") == null
                        ? null
                        : rs.getTimestamp("next_retry_at").toInstant(),
                    rs.getString("failure_category")))
        .optional();
  }

  public Map<Long, RefundSums> refundSums(Collection<Long> invoiceIds) {
    Map<Long, RefundSums> result = new HashMap<>();
    if (invoiceIds.isEmpty()) {
      return result;
    }
    List<Object[]> rows =
        jdbcClient
            .sql(
                """
                SELECT invoice_id,
                       COALESCE(sum(refund_amount) FILTER (WHERE status = 'COMPLETED'), 0) AS refunded,
                       COALESCE(sum(refund_amount)
                                FILTER (WHERE status IN ('APPROVED','PROCESSING','VERIFYING')), 0)
                         AS reserved
                FROM refund_request WHERE invoice_id IN (:ids) GROUP BY invoice_id
                """)
            .param("ids", invoiceIds)
            .query((rs, n) -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)})
            .list();
    for (Object[] row : rows) {
      result.put((Long) row[0], new RefundSums((Long) row[1], (Long) row[2]));
    }
    return result;
  }

  public Optional<Instant> findActiveCancellationEffectiveAt(long subscriptionId) {
    return jdbcClient
        .sql(
            "SELECT effective_at FROM subscription_cancellation WHERE subscription_id ="
                + " :subscriptionId AND revoked_at IS NULL AND effective_at > now()"
                + " ORDER BY id DESC LIMIT 1")
        .param("subscriptionId", subscriptionId)
        .query((rs, n) -> rs.getTimestamp(1).toInstant())
        .optional();
  }

  public Optional<SupplierRow> findSupplier(int versionNo) {
    return jdbcClient
        .sql(
            "SELECT business_name, representative_name, business_number, address, version_no"
                + " FROM company_service_info WHERE version_no = :versionNo")
        .param("versionNo", versionNo)
        .query(
            (rs, n) ->
                new SupplierRow(
                    rs.getString("business_name"),
                    rs.getString("representative_name"),
                    rs.getString("business_number"),
                    rs.getString("address"),
                    rs.getInt("version_no")))
        .optional();
  }

  public List<TaxDocumentRow> findTaxDocuments(long invoiceId) {
    return jdbcClient
        .sql(
            """
            SELECT d.id, d.document_kind, d.status, d.issued_on, r.receiver_email,
                   d.supply_amount, d.vat_amount
            FROM tax_document d LEFT JOIN tax_invoice_recipient r ON r.id = d.recipient_id
            WHERE d.billing_invoice_id = :invoiceId ORDER BY d.recorded_at DESC, d.id DESC
            """)
        .param("invoiceId", invoiceId)
        .query(
            (rs, n) ->
                new TaxDocumentRow(
                    rs.getLong("id"),
                    rs.getString("document_kind"),
                    rs.getString("status"),
                    rs.getDate("issued_on") == null ? null : rs.getDate("issued_on").toLocalDate(),
                    rs.getString("receiver_email"),
                    (Long) rs.getObject("supply_amount"),
                    (Long) rs.getObject("vat_amount")))
        .list();
  }

  public Optional<Instant> findTrialEventFixedEnd(long trialEventId) {
    return jdbcClient
        .sql("SELECT fixed_free_ends_at FROM trial_event WHERE id = :id")
        .param("id", trialEventId)
        .query((rs, n) -> rs.getTimestamp(1))
        .optional()
        .map(Timestamp::toInstant);
  }

  public Map<Long, String> findPriceVersions(Collection<Long> priceScheduleIds) {
    Map<Long, String> result = new HashMap<>();
    if (priceScheduleIds.isEmpty()) {
      return result;
    }
    jdbcClient
        .sql("SELECT id, version FROM price_schedule WHERE id IN (:ids)")
        .param("ids", priceScheduleIds)
        .query((rs, n) -> new Object[] {rs.getLong(1), rs.getString(2)})
        .list()
        .forEach(row -> result.put((Long) row[0], (String) row[1]));
    return result;
  }

  public Optional<OfficeSummaryRow> findOfficeSummary(long officeId) {
    return jdbcClient
        .sql(
            "SELECT name, representative_name, business_registration_number FROM office"
                + " WHERE id = :officeId")
        .param("officeId", officeId)
        .query(
            (rs, n) ->
                new OfficeSummaryRow(
                    rs.getString("name"),
                    rs.getString("representative_name"),
                    rs.getString("business_registration_number")))
        .optional();
  }

  private static TrialEventDetail mapTrialEvent(java.sql.ResultSet rs, int n)
      throws java.sql.SQLException {
    Timestamp fixed = rs.getTimestamp("fixed_free_ends_at");
    return new TrialEventDetail(
        rs.getLong("id"),
        rs.getTimestamp("starts_at").toInstant(),
        rs.getTimestamp("ends_at").toInstant(),
        rs.getString("free_end_mode"),
        fixed == null ? null : fixed.toInstant(),
        rs.getBoolean("office_created_during"),
        rs.getBoolean("first_application_during"));
  }

  private static PriceScheduleRow mapPrice(java.sql.ResultSet rs, int n)
      throws java.sql.SQLException {
    return new PriceScheduleRow(
        rs.getLong("id"),
        rs.getString("version"),
        rs.getLong("solo_amount"),
        rs.getLong("team_first_extra"),
        rs.getLong("team_after_four_extra"),
        rs.getTimestamp("effective_at").toInstant(),
        rs.getString("audience"));
  }

  public record PriceScheduleRow(
      long id,
      String version,
      long soloAmount,
      long teamFirstExtra,
      long teamAfterFourExtra,
      Instant effectiveAt,
      String audience) {}

  public record ApprovedAgreementRow(
      long id, long priceScheduleId, Instant priceStartsAt, Instant priceEndsAt) {}

  public record TrialEventRow(
      long id, Instant endsAt, String freeEndMode, Instant fixedFreeEndsAt) {}

  public record LatestInvoiceRow(
      long id, String status, Instant nextRetryAt, String lastFailureCategory) {}

  public record TrialEventDetail(
      long id,
      Instant startsAt,
      Instant endsAt,
      String freeEndMode,
      Instant fixedFreeEndsAt,
      boolean officeCreatedDuring,
      boolean firstApplicationDuring) {}

  public record StartCustomerEventRow(TrialEventDetail event, Instant approvedAt) {}

  public record OfficeSummaryRow(
      String name, String representativeName, String businessRegistrationNumber) {}

  public record RefundSums(long refunded, long reserved) {}

  public record SupplierRow(
      String businessName,
      String representativeName,
      String businessNumber,
      String address,
      int versionNo) {}

  public record TaxDocumentRow(
      long id,
      String documentKind,
      String status,
      java.time.LocalDate issuedOn,
      String receiverEmail,
      Long supplyAmount,
      Long vatAmount) {}
}
