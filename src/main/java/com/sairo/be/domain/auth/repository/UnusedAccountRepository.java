package com.sairo.be.domain.auth.repository;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class UnusedAccountRepository {

  private final JdbcClient jdbcClient;

  public UnusedAccountRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean isUnused(long userId, Instant now) {
    return jdbcClient
        .sql(
            """
            SELECT NOT EXISTS (SELECT 1 FROM terms_agreement a
                                 JOIN terms_catalog c ON c.terms_code = a.terms_code
                                  AND c.terms_version = a.terms_version
                                WHERE a.user_id = :id
                                  AND NOT (a.agreed AND c.required
                                       AND a.consent_path IN ('SIGNUP_EMAIL', 'SIGNUP_KAKAO')))
               AND NOT EXISTS (SELECT 1 FROM consent_notice_delivery WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM legal_notice_confirmation WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM legal_kakao_unlink_event WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM office_registration WHERE applicant_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM internal_test_office_application
                                WHERE applicant_user_id = :id OR staff_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM office_membership WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM office_membership_invitation i
                                 JOIN app_user u ON lower(u.email) = i.email
                                WHERE u.id = :id AND i.cancelled_at IS NULL AND i.expires_at > :now)
               AND NOT EXISTS (SELECT 1 FROM subscription_purchase_consent WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM billing_flat_rate_contract
                                WHERE confirmed_by_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM billing_flat_rate_paid_consent
                                WHERE consented_by_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM billing_launch_paid_promotion_withdrawal
                                WHERE withdrawn_by_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM billing_general_flat_rate_evidence WHERE user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM office_subprocessing_consent_event
                                WHERE recorded_by_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM property_access_approval WHERE revoked_by_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM notification WHERE recipient_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM support_inquiry WHERE requester_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM privacy_request WHERE requester_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM return_grant WHERE granted_to_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM archive_grant WHERE granted_to_user_id = :id)
               AND NOT EXISTS (SELECT 1 FROM member_emergency_suspension WHERE user_id = :id)
            """)
        .param("id", userId)
        .param("now", Timestamp.from(now))
        .query(Boolean.class)
        .single();
  }
}
