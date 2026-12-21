package com.sairo.be.domain.ops.repository;

import com.sairo.be.domain.ops.entity.OnsiteTypes;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class OfficeOnsiteRepository {

  private static final String DESIGNATION_SELECT =
      """
      SELECT d.id, d.registration_id, d.registration_authority, d.real_estate_license_number,
             d.business_registration_number, d.basis, d.reason_note, d.status,
             d.proposed_by_operator_id, pa.name AS proposed_by_name, d.proposed_at,
             d.approved_by_operator_id, aa.name AS approved_by_name, d.approved_at, d.expires_at,
             d.revoked_at, d.revoke_reason, d.consumed_registration_id
        FROM office_onsite_designation d
        JOIN operator_account pa ON pa.id = d.proposed_by_operator_id
        LEFT JOIN operator_account aa ON aa.id = d.approved_by_operator_id
      """;

  private static final String CHECK_SELECT =
      """
      SELECT c.id, c.registration_id, c.designation_id, c.applicant_user_id, c.outcome, c.basis,
             c.official_source_type, c.official_lookup_result, c.official_checked_at,
             c.business_status, c.license_number_verified, c.business_status_verified,
             c.representative_authority_verified, c.identity_verified, c.official_source_note,
             c.field_check_note, c.memo, c.facts_digest, c.recorded_by_operator_id,
             o.name AS recorded_by_name, c.recorded_at
        FROM office_registration_onsite_check c
        JOIN operator_account o ON o.id = c.recorded_by_operator_id
      """;

  private final JdbcClient jdbcClient;

  public OfficeOnsiteRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public record DesignationRow(
      long id,
      long registrationId,
      String registrationAuthority,
      String realEstateLicenseNumber,
      String businessRegistrationNumber,
      String basis,
      String reasonNote,
      OnsiteTypes.DesignationStatus status,
      long proposedByOperatorId,
      String proposedByName,
      Instant proposedAt,
      Long approvedByOperatorId,
      String approvedByName,
      Instant approvedAt,
      Instant expiresAt,
      Instant revokedAt,
      String revokeReason,
      Long consumedRegistrationId) {

    public boolean usableAt(Instant now) {
      return status == OnsiteTypes.DesignationStatus.APPROVED
          && expiresAt != null
          && expiresAt.isAfter(now);
    }
  }

  public record CheckRow(
      long id,
      long registrationId,
      long designationId,
      long applicantUserId,
      OnsiteTypes.Outcome outcome,
      String basis,
      String officialSourceType,
      String officialLookupResult,
      Instant officialCheckedAt,
      String businessStatus,
      boolean licenseNumberVerified,
      boolean businessStatusVerified,
      boolean representativeAuthorityVerified,
      boolean identityVerified,
      String officialSourceNote,
      String fieldCheckNote,
      String memo,
      String factsDigest,
      long recordedByOperatorId,
      String recordedByName,
      Instant recordedAt) {}

  public record ApprovalRow(
      long id,
      long registrationId,
      long checkId,
      long designationId,
      long officeId,
      long recordedByOperatorId,
      String recordedByName,
      Instant recordedAt,
      long approvedByOperatorId,
      String approvedByName,
      Instant approvedAt,
      String basis,
      String result) {}

  public record ApplicantRow(long userId, String name, String phone, boolean active) {}

  public Optional<Long> insertDesignation(
      long registrationId,
      String authority,
      String license,
      String businessNumber,
      String reasonNote,
      long operatorId,
      Instant now) {
    return jdbcClient
        .sql(
            """
            INSERT INTO office_onsite_designation
                (registration_id, registration_authority, real_estate_license_number,
                 business_registration_number, basis, reason_note, status,
                 proposed_by_operator_id, proposed_at)
            VALUES (:registration, :authority, :license, :businessNumber, 'DIRECT_VISIT', :reason,
                    'PROPOSED', :operator, :now)
            ON CONFLICT (registration_authority, real_estate_license_number)
                WHERE status IN ('PROPOSED', 'APPROVED') DO NOTHING
            RETURNING id
            """)
        .param("registration", registrationId)
        .param("authority", authority)
        .param("license", license)
        .param("businessNumber", businessNumber)
        .param("reason", reasonNote)
        .param("operator", operatorId)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .optional();
  }

  public boolean officeExists(String license, String businessNumber) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM office WHERE real_estate_license_number = :license"
                + " OR business_registration_number = :businessNumber)")
        .param("license", license)
        .param("businessNumber", businessNumber)
        .query(Boolean.class)
        .single();
  }

  public Optional<DesignationRow> findDesignation(long id) {
    return jdbcClient
        .sql(DESIGNATION_SELECT + " WHERE d.id = :id")
        .param("id", id)
        .query(this::mapDesignation)
        .optional();
  }

  public Optional<DesignationRow> lockDesignation(long id) {
    jdbcClient
        .sql("SELECT id FROM office_onsite_designation WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query(Long.class)
        .optional();
    return findDesignation(id);
  }

  public Optional<DesignationRow> lockOpenDesignation(long registrationId) {
    Optional<Long> id =
        jdbcClient
            .sql(
                "SELECT id FROM office_onsite_designation WHERE registration_id = :registration"
                    + " AND status IN ('PROPOSED', 'APPROVED') FOR UPDATE")
            .param("registration", registrationId)
            .query(Long.class)
            .optional();
    return id.flatMap(this::findDesignation);
  }

  public Optional<DesignationRow> latestDesignation(long registrationId) {
    return jdbcClient
        .sql(
            DESIGNATION_SELECT
                + " WHERE d.registration_id = :registration ORDER BY d.id DESC LIMIT 1")
        .param("registration", registrationId)
        .query(this::mapDesignation)
        .optional();
  }

  public List<Long> revokeExpiredDesignations(
      String authority, String license, long operatorId, Instant now) {
    return jdbcClient
        .sql(
            "UPDATE office_onsite_designation SET status = 'REVOKED', revoked_by_operator_id ="
                + " :operator, revoked_at = :now, revoke_reason = '지정 만료로 자동 회수' WHERE"
                + " registration_authority = :authority AND real_estate_license_number ="
                + " :license AND status = 'APPROVED' AND expires_at <= :now RETURNING id")
        .param("operator", operatorId)
        .param("now", Timestamp.from(now))
        .param("authority", authority)
        .param("license", license)
        .query(Long.class)
        .list();
  }

  public List<DesignationRow> listDesignations(String status, int limit, int offset) {
    return jdbcClient
        .sql(
            DESIGNATION_SELECT
                + " WHERE (CAST(:status AS VARCHAR) IS NULL OR d.status = :status)"
                + " ORDER BY d.id DESC LIMIT :limit OFFSET :offset")
        .param("status", status)
        .param("limit", limit)
        .param("offset", offset)
        .query(this::mapDesignation)
        .list();
  }

  public long countDesignations(String status) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM office_onsite_designation WHERE (CAST(:status AS VARCHAR) IS"
                + " NULL OR status = :status)")
        .param("status", status)
        .query(Long.class)
        .single();
  }

  public void approveDesignation(long id, long operatorId, Instant now, Instant expiresAt) {
    requireOneRow(
        jdbcClient
            .sql(
                "UPDATE office_onsite_designation SET status = 'APPROVED',"
                    + " approved_by_operator_id = :operator, approved_at = :now, expires_at ="
                    + " :expiresAt WHERE id = :id AND status = 'PROPOSED'")
            .param("id", id)
            .param("operator", operatorId)
            .param("now", Timestamp.from(now))
            .param("expiresAt", Timestamp.from(expiresAt))
            .update());
  }

  public void revokeDesignation(long id, long operatorId, String reason, Instant now) {
    requireOneRow(
        jdbcClient
            .sql(
                "UPDATE office_onsite_designation SET status = 'REVOKED', revoked_by_operator_id"
                    + " = :operator, revoked_at = :now, revoke_reason = :reason WHERE id = :id"
                    + " AND status IN ('PROPOSED', 'APPROVED')")
            .param("id", id)
            .param("operator", operatorId)
            .param("reason", reason)
            .param("now", Timestamp.from(now))
            .update());
  }

  public void consumeDesignation(long id, long registrationId, Instant now) {
    requireOneRow(
        jdbcClient
            .sql(
                "UPDATE office_onsite_designation SET status = 'CONSUMED',"
                    + " consumed_registration_id = :registration, consumed_at = :now WHERE id ="
                    + " :id AND status = 'APPROVED'")
            .param("id", id)
            .param("registration", registrationId)
            .param("now", Timestamp.from(now))
            .update());
  }

  public ApplicantRow lockApplicant(long userId) {
    return jdbcClient
        .sql(
            "SELECT id, name, phone, account_status FROM app_user WHERE id = :id FOR NO KEY UPDATE")
        .param("id", userId)
        .query(
            (rs, i) ->
                new ApplicantRow(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("phone"),
                    "ACTIVE".equals(rs.getString("account_status"))))
        .single();
  }

  public record NewCheck(
      long registrationId,
      long designationId,
      long applicantUserId,
      long recordedByOperatorId,
      Instant recordedAt,
      OnsiteTypes.Outcome outcome,
      OnsiteTypes.SourceType sourceType,
      OnsiteTypes.LookupResult lookupResult,
      Instant officialCheckedAt,
      OnsiteTypes.BusinessStatus businessStatus,
      boolean licenseNumberVerified,
      boolean businessStatusVerified,
      boolean representativeAuthorityVerified,
      boolean identityVerified,
      String officialSourceNote,
      String fieldCheckNote,
      String memo,
      String factsDigest) {}

  public long insertCheck(NewCheck check) {
    return jdbcClient
        .sql(
            """
            INSERT INTO office_registration_onsite_check
                (registration_id, designation_id, applicant_user_id, recorded_by_operator_id,
                 recorded_at, basis, outcome, official_source_type, official_lookup_result,
                 official_checked_at, business_status, license_number_verified,
                 business_status_verified, representative_authority_verified, identity_verified,
                 official_source_note, field_check_note, memo, facts_digest)
            VALUES (:registration, :designation, :applicant, :operator, :recordedAt,
                    'ONSITE_VISIT', :outcome, :sourceType, :lookupResult, :checkedAt,
                    :businessStatus, :license, :statusVerified, :authority, :identity,
                    :sourceNote, :fieldNote, :memo, :digest)
            RETURNING id
            """)
        .param("registration", check.registrationId())
        .param("designation", check.designationId())
        .param("applicant", check.applicantUserId())
        .param("operator", check.recordedByOperatorId())
        .param("recordedAt", Timestamp.from(check.recordedAt()))
        .param("outcome", check.outcome().name())
        .param("sourceType", check.sourceType().name())
        .param("lookupResult", check.lookupResult().name())
        .param("checkedAt", Timestamp.from(check.officialCheckedAt()))
        .param("businessStatus", check.businessStatus().name())
        .param("license", check.licenseNumberVerified())
        .param("statusVerified", check.businessStatusVerified())
        .param("authority", check.representativeAuthorityVerified())
        .param("identity", check.identityVerified())
        .param("sourceNote", check.officialSourceNote())
        .param("fieldNote", check.fieldCheckNote())
        .param("memo", check.memo())
        .param("digest", check.factsDigest())
        .query(Long.class)
        .single();
  }

  public Optional<CheckRow> latestCheck(long registrationId) {
    return jdbcClient
        .sql(CHECK_SELECT + " WHERE c.registration_id = :registration ORDER BY c.id DESC LIMIT 1")
        .param("registration", registrationId)
        .query(this::mapCheck)
        .optional();
  }

  public Optional<CheckRow> findCheck(long checkId) {
    return jdbcClient
        .sql(CHECK_SELECT + " WHERE c.id = :id")
        .param("id", checkId)
        .query(this::mapCheck)
        .optional();
  }

  public boolean hasSwitchedToEvidence(long registrationId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM office_registration_onsite_check WHERE registration_id"
                + " = :registration AND outcome = 'SWITCHED_TO_EVIDENCE')")
        .param("registration", registrationId)
        .query(Boolean.class)
        .single();
  }

  public record NewApproval(
      long registrationId,
      long checkId,
      long designationId,
      long officeId,
      long recordedByOperatorId,
      long approvedByOperatorId,
      Instant approvedAt,
      String officialSourceNote,
      String memo) {}

  public long insertApproval(NewApproval approval) {
    return jdbcClient
        .sql(
            """
            INSERT INTO office_registration_onsite_approval
                (registration_id, check_id, designation_id, office_id, recorded_by_operator_id,
                 approved_by_operator_id, approved_at, basis, result, license_number_verified,
                 business_status_verified, representative_authority_verified, identity_verified,
                 official_source_note, memo)
            VALUES (:registration, :check, :designation, :office, :recorder, :approver, :now,
                    'ONSITE_VISIT', 'APPROVED', true, true, true, true, :note, :memo)
            RETURNING id
            """)
        .param("registration", approval.registrationId())
        .param("check", approval.checkId())
        .param("designation", approval.designationId())
        .param("office", approval.officeId())
        .param("recorder", approval.recordedByOperatorId())
        .param("approver", approval.approvedByOperatorId())
        .param("now", Timestamp.from(approval.approvedAt()))
        .param("note", approval.officialSourceNote())
        .param("memo", approval.memo())
        .query(Long.class)
        .single();
  }

  public Optional<ApprovalRow> approval(long registrationId) {
    return jdbcClient
        .sql(
            """
            SELECT a.id, a.registration_id, a.check_id, a.designation_id, a.office_id,
                   a.recorded_by_operator_id, ro.name AS recorded_by_name, c.recorded_at,
                   a.approved_by_operator_id, ao.name AS approved_by_name, a.approved_at,
                   a.basis, a.result
              FROM office_registration_onsite_approval a
              JOIN office_registration_onsite_check c ON c.id = a.check_id
              JOIN operator_account ro ON ro.id = a.recorded_by_operator_id
              JOIN operator_account ao ON ao.id = a.approved_by_operator_id
             WHERE a.registration_id = :registration
            """)
        .param("registration", registrationId)
        .query(
            (rs, i) ->
                new ApprovalRow(
                    rs.getLong("id"),
                    rs.getLong("registration_id"),
                    rs.getLong("check_id"),
                    rs.getLong("designation_id"),
                    rs.getLong("office_id"),
                    rs.getLong("recorded_by_operator_id"),
                    rs.getString("recorded_by_name"),
                    rs.getTimestamp("recorded_at").toInstant(),
                    rs.getLong("approved_by_operator_id"),
                    rs.getString("approved_by_name"),
                    rs.getTimestamp("approved_at").toInstant(),
                    rs.getString("basis"),
                    rs.getString("result")))
        .optional();
  }

  private static void requireOneRow(int updated) {
    if (updated != 1) {
      throw new IllegalStateException("현장 확인 대상 지정 갱신 결과가 한 건이 아닙니다.");
    }
  }

  private DesignationRow mapDesignation(ResultSet rs, int rowNum) throws SQLException {
    return new DesignationRow(
        rs.getLong("id"),
        rs.getLong("registration_id"),
        rs.getString("registration_authority"),
        rs.getString("real_estate_license_number"),
        rs.getString("business_registration_number"),
        rs.getString("basis"),
        rs.getString("reason_note"),
        OnsiteTypes.DesignationStatus.valueOf(rs.getString("status")),
        rs.getLong("proposed_by_operator_id"),
        rs.getString("proposed_by_name"),
        rs.getTimestamp("proposed_at").toInstant(),
        (Long) rs.getObject("approved_by_operator_id"),
        rs.getString("approved_by_name"),
        instant(rs, "approved_at"),
        instant(rs, "expires_at"),
        instant(rs, "revoked_at"),
        rs.getString("revoke_reason"),
        (Long) rs.getObject("consumed_registration_id"));
  }

  private CheckRow mapCheck(ResultSet rs, int rowNum) throws SQLException {
    return new CheckRow(
        rs.getLong("id"),
        rs.getLong("registration_id"),
        rs.getLong("designation_id"),
        rs.getLong("applicant_user_id"),
        OnsiteTypes.Outcome.valueOf(rs.getString("outcome")),
        rs.getString("basis"),
        rs.getString("official_source_type"),
        rs.getString("official_lookup_result"),
        rs.getTimestamp("official_checked_at").toInstant(),
        rs.getString("business_status"),
        rs.getBoolean("license_number_verified"),
        rs.getBoolean("business_status_verified"),
        rs.getBoolean("representative_authority_verified"),
        rs.getBoolean("identity_verified"),
        rs.getString("official_source_note"),
        rs.getString("field_check_note"),
        rs.getString("memo"),
        rs.getString("facts_digest"),
        rs.getLong("recorded_by_operator_id"),
        rs.getString("recorded_by_name"),
        rs.getTimestamp("recorded_at").toInstant());
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
