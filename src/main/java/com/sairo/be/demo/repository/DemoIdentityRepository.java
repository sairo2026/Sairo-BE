package com.sairo.be.demo.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("demo")
@Repository
public class DemoIdentityRepository {

  private final JdbcClient jdbc;

  public DemoIdentityRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public String currentDatabase() {
    return jdbc.sql("SELECT current_database()").query(String.class).single();
  }

  public Optional<Long> findUserId(String providerKey) {
    return jdbc.sql("SELECT id FROM app_user WHERE kakao_provider_key = :key")
        .param("key", providerKey)
        .query(Long.class)
        .optional();
  }

  public long insertUser(
      String providerKey, String referenceEmail, String phone, String name, Instant createdAt) {
    return jdbc.sql(
            """
            INSERT INTO app_user (kakao_provider_key, kakao_reference_email, phone, name, created_at)
            VALUES (:key, :email, :phone, :name, :createdAt)
            RETURNING id
            """)
        .param("key", providerKey)
        .param("email", referenceEmail)
        .param("phone", phone)
        .param("name", name)
        .param("createdAt", Timestamp.from(createdAt))
        .query(Long.class)
        .single();
  }

  public void insertSignupTerms(long userId, Instant now) {
    jdbc.sql(
            """
            INSERT INTO terms_agreement (user_id, terms_code, terms_version, agreed, recorded_at, consent_path)
            SELECT :user, c.terms_code, c.terms_version, c.terms_code <> 'MARKETING', :now, 'SIGNUP_KAKAO'
              FROM (SELECT DISTINCT ON (terms_code) terms_code, terms_version
                      FROM terms_catalog
                     WHERE display_context = 'SIGNUP' AND effective_at <= :now
                     ORDER BY terms_code, effective_at DESC) c
            """)
        .param("user", userId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public Optional<Long> findOfficeId(String authority, String licenseNumber) {
    return jdbc.sql(
            "SELECT id FROM office WHERE registration_authority = :authority"
                + " AND real_estate_license_number = :license")
        .param("authority", authority)
        .param("license", licenseNumber)
        .query(Long.class)
        .optional();
  }

  public long insertOffice(OfficeRow office, Instant createdAt) {
    return jdbc.sql(
            """
            INSERT INTO office (name, entity_type, registration_authority, real_estate_license_number,
                business_registration_number, representative_name, representative_phone, address,
                created_at, updated_at)
            VALUES (:name, 'INDIVIDUAL', :authority, :license, :business, :representative, :phone,
                :address, :createdAt, :createdAt)
            RETURNING id
            """)
        .param("name", office.name())
        .param("authority", office.authority())
        .param("license", office.licenseNumber())
        .param("business", office.businessNumber())
        .param("representative", office.representativeName())
        .param("phone", office.representativePhone())
        .param("address", office.address())
        .param("createdAt", Timestamp.from(createdAt))
        .query(Long.class)
        .single();
  }

  public void insertApprovedRegistration(
      long applicantUserId, long officeId, Instant createdAt, Instant reviewedAt) {
    jdbc.sql(
            """
            INSERT INTO office_registration (applicant_user_id, entity_type, registration_authority,
                real_estate_license_number, business_registration_number, requested_office_name,
                requested_representative_name, requested_representative_phone, requested_address,
                applicant_registration_relation, status, resulting_office_id, reviewed_at,
                resolved_at, created_at, updated_at)
            SELECT :applicant, entity_type, registration_authority, real_estate_license_number,
                   business_registration_number, name, representative_name, representative_phone,
                   address, 'OWNER', 'APPROVED', id, :reviewedAt, :reviewedAt, :createdAt, :reviewedAt
              FROM office WHERE id = :office
            """)
        .param("applicant", applicantUserId)
        .param("office", officeId)
        .param("createdAt", Timestamp.from(createdAt))
        .param("reviewedAt", Timestamp.from(reviewedAt))
        .update();
  }

  public Optional<Long> findApprovedMembershipId(long officeId, long userId) {
    return jdbc.sql(
            "SELECT id FROM office_membership WHERE office_id = :office AND user_id = :user"
                + " AND status = 'APPROVED'")
        .param("office", officeId)
        .param("user", userId)
        .query(Long.class)
        .optional();
  }

  public long insertApprovedMembership(
      long officeId,
      long userId,
      String role,
      String requestSource,
      String qualificationNumber,
      Instant createdAt,
      Instant approvedAt) {
    boolean staff = !"OWNER".equals(role);
    return jdbc.sql(
            """
            INSERT INTO office_membership (office_id, user_id, role, status, request_source,
                qualification_number, employment_report_confirmed, training_confirmed,
                approved_at, resolved_at, created_at, updated_at)
            VALUES (:office, :user, :role, 'APPROVED', :source, :qualification, :staffConfirmed,
                :staffConfirmed, :approvedAt, :approvedAt, :createdAt, :approvedAt)
            RETURNING id
            """)
        .param("office", officeId)
        .param("user", userId)
        .param("role", role)
        .param("source", requestSource)
        .param("qualification", qualificationNumber)
        .param(
            "staffConfirmed",
            staff && qualificationNumber != null ? Boolean.TRUE : null,
            java.sql.Types.BOOLEAN)
        .param("approvedAt", Timestamp.from(approvedAt))
        .param("createdAt", Timestamp.from(createdAt))
        .query(Long.class)
        .single();
  }

  public void insertRoster(
      long officeId, long membershipId, String personName, String qualification, LocalDate start) {
    jdbc.sql(
            """
            INSERT INTO employment_roster (office_id, membership_id, person_name, legal_qualification,
                employment_start_date, confirmation_source)
            VALUES (:office, :membership, :name, :qualification, :start, 'MANUAL_ENTRY')
            """)
        .param("office", officeId)
        .param("membership", membershipId)
        .param("name", personName)
        .param("qualification", qualification)
        .param("start", start)
        .update();
  }

  public Optional<Long> findOperatorId(String providerKey) {
    return jdbc.sql("SELECT id FROM operator_account WHERE kakao_provider_key = :key")
        .param("key", providerKey)
        .query(Long.class)
        .optional();
  }

  public long insertOperator(
      String providerKey, String name, String role, String encryptedSecret, Instant createdAt) {
    long id =
        jdbc.sql(
                """
                INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,
                    totp_secret_encrypted, created_at)
                VALUES (:key, :name, 'ACTIVE', true, :secret, :createdAt)
                RETURNING id
                """)
            .param("key", providerKey)
            .param("name", name)
            .param("secret", encryptedSecret)
            .param("createdAt", Timestamp.from(createdAt))
            .query(Long.class)
            .single();
    jdbc.sql(
            "INSERT INTO operator_role_assignment (operator_account_id, role, assigned_at)"
                + " VALUES (:id, :role, :createdAt)")
        .param("id", id)
        .param("role", role)
        .param("createdAt", Timestamp.from(createdAt))
        .update();
    return id;
  }

  public Optional<Long> findCampaignId(String code) {
    return jdbc.sql("SELECT id FROM promotion_campaign WHERE code = :code")
        .param("code", code)
        .query(Long.class)
        .optional();
  }

  public long insertCampaign(
      String code,
      String name,
      Instant startsAt,
      Instant endsAt,
      long createdBy,
      long activatedBy,
      Instant createdAt) {
    return jdbc.sql(
            """
            INSERT INTO promotion_campaign (name, code, application_starts_at, application_ends_at,
                free_months, status, created_by_operator_id, activated_by_operator_id, created_at,
                self_redeemable)
            VALUES (:name, :code, :startsAt, :endsAt, 3, 'ACTIVE', :createdBy, :activatedBy,
                :createdAt, false)
            RETURNING id
            """)
        .param("name", name)
        .param("code", code)
        .param("startsAt", Timestamp.from(startsAt))
        .param("endsAt", Timestamp.from(endsAt))
        .param("createdBy", createdBy)
        .param("activatedBy", activatedBy)
        .param("createdAt", Timestamp.from(createdAt))
        .query(Long.class)
        .single();
  }

  public boolean hasSubscription(long officeId) {
    return jdbc.sql("SELECT EXISTS (SELECT 1 FROM subscription WHERE office_id = :office)")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public void insertTrialSubscription(
      long officeId, long campaignId, Instant startedAt, Instant endsAt, Instant createdAt) {
    jdbc.sql(
            """
            INSERT INTO subscription (office_id, plan, status, trial_started_at, trial_ends_at,
                first_billing_scheduled_at, promotion_campaign_id, created_at, updated_at)
            VALUES (:office, 'TEAM', 'TRIAL', :startedAt, :endsAt, :endsAt, :campaign, :createdAt,
                :createdAt)
            """)
        .param("office", officeId)
        .param("campaign", campaignId)
        .param("startedAt", Timestamp.from(startedAt))
        .param("endsAt", Timestamp.from(endsAt))
        .param("createdAt", Timestamp.from(createdAt))
        .update();
  }

  public void refreshTrialSubscription(long officeId, Instant endsAt, Instant now) {
    jdbc.sql(
            """
            UPDATE subscription
               SET trial_ends_at = :endsAt, first_billing_scheduled_at = :endsAt, updated_at = :now,
                   version = version + 1
             WHERE office_id = :office AND status = 'TRIAL' AND trial_started_at < :endsAt
            """)
        .param("office", officeId)
        .param("endsAt", Timestamp.from(endsAt))
        .param("now", Timestamp.from(now))
        .update();
  }

  public void insertActiveSubscription(
      long officeId, Instant periodStart, Instant periodEnd, Instant createdAt) {
    jdbc.sql(
            """
            INSERT INTO subscription (office_id, plan, status, current_period_start,
                current_period_end, cycle_anchor_at, first_billing_scheduled_at, created_at,
                updated_at)
            VALUES (:office, 'TEAM', 'ACTIVE', :start, :end, :start, :start, :createdAt, :createdAt)
            """)
        .param("office", officeId)
        .param("start", Timestamp.from(periodStart))
        .param("end", Timestamp.from(periodEnd))
        .param("createdAt", Timestamp.from(createdAt))
        .update();
  }

  public void refreshActiveSubscription(
      long officeId, Instant periodStart, Instant periodEnd, Instant now) {
    jdbc.sql(
            """
            UPDATE subscription
               SET current_period_start = :start, current_period_end = :end,
                   cycle_anchor_at = :start, updated_at = :now, version = version + 1
             WHERE office_id = :office AND status = 'ACTIVE'
            """)
        .param("office", officeId)
        .param("start", Timestamp.from(periodStart))
        .param("end", Timestamp.from(periodEnd))
        .param("now", Timestamp.from(now))
        .update();
  }

  public boolean hasBillingCustomer(long officeId) {
    return jdbc.sql("SELECT EXISTS (SELECT 1 FROM billing_customer WHERE office_id = :office)")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public void insertStubBillingCustomer(
      long officeId,
      String customerKey,
      String encryptedBillingKey,
      String cardIssuer,
      String cardLast4,
      String merchantId,
      String credentialRef,
      Instant registeredAt) {
    jdbc.sql(
            """
            INSERT INTO billing_customer (office_id, toss_customer_key, billing_key_encrypted,
                billing_key_registered_at, card_issuer, card_last4, billing_key_pg_environment,
                billing_key_pg_merchant_id, billing_key_pg_credential_ref)
            VALUES (:office, :customerKey, :billingKey, :registeredAt, :issuer, :last4, 'TEST',
                :merchant, :credential)
            """)
        .param("office", officeId)
        .param("customerKey", customerKey)
        .param("billingKey", encryptedBillingKey)
        .param("registeredAt", Timestamp.from(registeredAt))
        .param("issuer", cardIssuer)
        .param("last4", cardLast4)
        .param("merchant", merchantId)
        .param("credential", credentialRef)
        .update();
  }

  public boolean hasPolicyEvidence(String evidenceReference) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM billing_launch_promotion_policy_revision"
                + " WHERE evidence_reference = :evidence)")
        .param("evidence", evidenceReference)
        .query(Boolean.class)
        .single();
  }

  public Optional<PolicyBase> findActiveSchedule() {
    return jdbc.sql(
            """
            SELECT joined_from, joined_through, free_months, capacity, public_title, public_description
              FROM billing_launch_promotion_policy_revision
             WHERE approved_at IS NOT NULL AND action IN ('SCHEDULE', 'EXTEND', 'RESUME')
             ORDER BY effective_at DESC, id DESC LIMIT 1
            """)
        .query(
            (rs, row) ->
                new PolicyBase(
                    rs.getObject("joined_from", LocalDate.class),
                    rs.getObject("joined_through", LocalDate.class),
                    rs.getInt("free_months"),
                    rs.getObject("capacity", Integer.class),
                    rs.getString("public_title"),
                    rs.getString("public_description")))
        .optional();
  }

  public long proposePolicy(
      long proposer,
      Instant effectiveAt,
      PolicyBase base,
      LocalDate joinedThrough,
      String evidence,
      String internalDescription) {
    return jdbc.sql(
            """
            INSERT INTO billing_launch_promotion_policy_revision (action, effective_at, joined_from,
                joined_through, free_months, evidence_reference, public_title, public_description,
                internal_description, capacity, proposed_by_operator_id)
            VALUES ('EXTEND', :effective, :from, :through, :months, :evidence, :title,
                :description, :internal, :capacity, :proposer)
            RETURNING id
            """)
        .param("effective", Timestamp.from(effectiveAt))
        .param("from", base.joinedFrom())
        .param("through", joinedThrough)
        .param("months", base.freeMonths())
        .param("evidence", evidence)
        .param("title", base.publicTitle())
        .param("description", base.publicDescription())
        .param("internal", internalDescription)
        .param("capacity", base.capacity(), java.sql.Types.INTEGER)
        .param("proposer", proposer)
        .query(Long.class)
        .single();
  }

  public void approvePolicy(long revisionId, long approver) {
    jdbc.sql(
            "UPDATE billing_launch_promotion_policy_revision SET approved_by_operator_id = :approver"
                + " WHERE id = :id AND approved_at IS NULL")
        .param("approver", approver)
        .param("id", revisionId)
        .update();
  }

  public void insertAudit(
      long operatorId, String actionType, String targetType, long targetId, Instant createdAt) {
    jdbc.sql(
            "INSERT INTO ops_audit_log (operator_account_id, action_type, target_type, target_id,"
                + " created_at) VALUES (:operator, :action, :targetType, :targetId, :createdAt)")
        .param("operator", operatorId)
        .param("action", actionType)
        .param("targetType", targetType)
        .param("targetId", targetId)
        .param("createdAt", Timestamp.from(createdAt))
        .update();
  }

  public record OfficeRow(
      String name,
      String authority,
      String licenseNumber,
      String businessNumber,
      String representativeName,
      String representativePhone,
      String address) {}

  public record PolicyBase(
      LocalDate joinedFrom,
      LocalDate joinedThrough,
      int freeMonths,
      Integer capacity,
      String publicTitle,
      String publicDescription) {}
}
