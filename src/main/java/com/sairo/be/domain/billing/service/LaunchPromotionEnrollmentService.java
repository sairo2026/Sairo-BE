package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Offer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class LaunchPromotionEnrollmentService {

  public static final String POLICY_VERSION = "DEC_2026_V1";

  private final JdbcClient jdbc;
  private final Clock clock;
  private final LaunchPromotionPolicyService policies;
  private final boolean enabled;
  private final Instant serviceAvailableAt;

  @Autowired
  public LaunchPromotionEnrollmentService(
      JdbcClient jdbc,
      Clock clock,
      LaunchPromotionPolicyService policies,
      @Value("${sairo.billing.launch-promotion-enabled:false}") boolean enabled,
      @Value("${sairo.billing.launch-promotion-service-available-at:}") String serviceAvailableAt) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.policies = policies;
    this.enabled = enabled;
    this.serviceAvailableAt = parseAvailability(serviceAvailableAt);
  }

  public LaunchPromotionEnrollmentService(
      JdbcClient jdbc, Clock clock, boolean enabled, String serviceAvailableAt) {
    this(jdbc, clock, new LaunchPromotionPolicyService(jdbc, clock), enabled, serviceAvailableAt);
  }

  public boolean isEnabled() {
    return enabled;
  }

  /** Records eligibility at the initial office approval after the registration is persisted. */
  @Transactional
  public Optional<Enrollment> observeVerifiedOffice(long officeId, Instant verifiedLegacyEndsAt) {
    if (!enabled) {
      return Optional.empty();
    }
    Optional<StoredEnrollment> existing = findStored(officeId);
    if (existing.isPresent()) {
      return Optional.of(activateIfReady(officeId, existing.get(), verifiedLegacyEndsAt));
    }

    lockPolicy();

    Optional<VerifiedOffice> verified = findVerifiedOffice(officeId);
    if (verified.isEmpty()) {
      return Optional.empty();
    }
    VerifiedOffice office = verified.get();
    var revision = policies.effectiveAt(office.joinedAt()).orElse(null);
    insert(officeId, office, offerFor(office, revision), revision, verifiedLegacyEndsAt);
    return findStored(officeId)
        .map(stored -> activateIfReady(officeId, stored, verifiedLegacyEndsAt));
  }

  @Transactional(readOnly = true)
  public boolean hasNoBenefit(long officeId) {
    return findVerifiedOffice(officeId)
        .filter(office -> offerWithoutRecord(office) == Offer.NONE)
        .isPresent();
  }

  @Transactional
  public boolean recordWithoutBenefit(long officeId) {
    lockPolicy();
    if (findStored(officeId).isEmpty()) {
      Optional<VerifiedOffice> office =
          findVerifiedOffice(officeId).filter(found -> offerWithoutRecord(found) == Offer.NONE);
      if (office.isEmpty()) {
        return false;
      }
      insert(officeId, office.get(), Offer.NONE, null, null);
    }
    return findStored(officeId)
        .map(StoredEnrollment::enrollment)
        .filter(recorded -> recorded.status() == Status.INELIGIBLE)
        .filter(recorded -> POLICY_VERSION.equals(recorded.policyVersion()))
        .isPresent();
  }

  void lockRecordedIdentity(long officeId) {
    jdbc.sql(
            "SELECT registration_authority, real_estate_license_number"
                + " FROM billing_launch_promotion_enrollment WHERE office_id = :office")
        .param("office", officeId)
        .query((rs, row) -> List.of(rs.getString(1), rs.getString(2)))
        .optional()
        .ifPresent(identity -> lockIdentity(jdbc, identity.get(0), identity.get(1)));
  }

  public static void lockIdentity(JdbcClient jdbc, String authority, String license) {
    jdbc.sql(
            """
            SELECT pg_advisory_xact_lock(hashtextextended(
                jsonb_build_array('launch-promotion', CAST(:policy AS text),
                    CAST(:authority AS text), office_license_key(CAST(:license AS text)))::text, 0))
            """)
        .param("policy", POLICY_VERSION)
        .param("authority", authority)
        .param("license", license)
        .query()
        .listOfRows();
  }

  private void lockPolicy() {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('billing:launch-policy', 0))")
        .query()
        .listOfRows();
  }

  private Offer offerWithoutRecord(VerifiedOffice office) {
    return offerFor(office, policies.effectiveAt(office.joinedAt()).orElse(null));
  }

  private Offer offerFor(VerifiedOffice office, LaunchPromotionPolicyService.Revision revision) {
    var generalWindow =
        revision != null
                && revision.isActive()
                && (revision.capacity() == null || policies.remainingCapacity(revision) > 0)
            ? revision.window()
            : null;
    return LaunchPromotionPolicy.evaluate(
            generalWindow, office.joinedAt(), office.interview(), office.outreach(), null, null)
        .offer();
  }

  private void insert(
      long officeId,
      VerifiedOffice office,
      Offer offer,
      LaunchPromotionPolicyService.Revision revision,
      Instant verifiedLegacyEndsAt) {
    int freeMonths = offer == Offer.GENERAL ? revision.freeMonths() : offer.freeMonths();
    jdbc.sql(
            """
            INSERT INTO billing_launch_promotion_enrollment
                (office_id, registration_authority, real_estate_license_number, policy_version,
                 offer, reason, status, joined_at, verified_legacy_ends_at,
                 policy_revision_id, free_months)
            VALUES (:officeId, :authority, :license, :policyVersion, :offer, :reason, :status,
                    :joinedAt, :legacyEndsAt, :policyRevisionId, :freeMonths)
            ON CONFLICT DO NOTHING
            """)
        .param("officeId", officeId)
        .param("authority", office.registrationAuthority())
        .param("license", office.realEstateLicenseNumber())
        .param("policyVersion", POLICY_VERSION)
        .param("offer", offer.name())
        .param("reason", reasonFor(offer))
        .param("status", (offer == Offer.NONE ? Status.INELIGIBLE : Status.PENDING).name())
        .param("joinedAt", Timestamp.from(office.joinedAt()))
        .param("legacyEndsAt", timestamp(verifiedLegacyEndsAt))
        .param("policyRevisionId", offer == Offer.GENERAL ? revision.id() : null)
        .param("freeMonths", freeMonths)
        .update();
  }

  /** Looks up the recorded decision for a caller-authorized office. */
  @Transactional(readOnly = true)
  public Optional<Enrollment> findByOffice(long officeId) {
    return findStored(officeId).map(StoredEnrollment::enrollment);
  }

  @Transactional(readOnly = true)
  public Instant currentTrialEndsAt(long officeId) {
    return jdbc.sql(
            """
            SELECT trial_ends_at FROM subscription
             WHERE office_id = :officeId AND status = 'TRIAL' AND trial_ends_at IS NOT NULL
            """)
        .param("officeId", officeId)
        .query((rs, row) -> instant(rs, "trial_ends_at"))
        .optional()
        .orElse(null);
  }

  /** Calculates pending periods in bounded batches after the approved availability time. */
  @Transactional
  public void activateDue(Instant now) {
    if (!enabled) {
      return;
    }
    recordMissingEligibility(now);
    if (serviceAvailableAt == null || serviceAvailableAt.isAfter(now)) {
      return;
    }
    List<PendingOffice> pending =
        jdbc.sql(
                """
                SELECT e.office_id, s.trial_ends_at
                  FROM billing_launch_promotion_enrollment e
                  JOIN office_registration r ON r.resulting_office_id = e.office_id
                  LEFT JOIN subscription s ON s.office_id = e.office_id
                 WHERE e.status = 'PENDING' AND e.policy_version = :policyVersion
                   AND r.status = 'APPROVED' AND e.joined_at <= :now
                 ORDER BY e.recorded_at, e.office_id
                 LIMIT 100 FOR UPDATE OF e SKIP LOCKED
                """)
            .param("policyVersion", POLICY_VERSION)
            .param("now", Timestamp.from(now))
            .query(
                (rs, row) ->
                    new PendingOffice(rs.getLong("office_id"), instant(rs, "trial_ends_at")))
            .list();
    for (PendingOffice office : pending) {
      StoredEnrollment stored = findStored(office.id()).orElseThrow();
      activateIfReady(office.id(), stored, office.legacyEndsAt());
    }
  }

  private void recordMissingEligibility(Instant now) {
    List<PendingOffice> unrecorded =
        jdbc.sql(
                """
                SELECT r.resulting_office_id AS office_id, s.trial_ends_at
                  FROM office_registration r
                  JOIN office o ON o.id = r.resulting_office_id AND o.closed_at IS NULL
                  LEFT JOIN subscription s ON s.office_id = o.id
                 WHERE r.status = 'APPROVED' AND r.reviewed_at <= :now
                   AND (EXISTS (
                       SELECT FROM billing_launch_promotion_policy_revision p
                        WHERE p.approved_at <= :now AND p.action IN ('SCHEDULE', 'RESUME', 'EXTEND')
                          AND (r.reviewed_at AT TIME ZONE 'Asia/Seoul')::date
                              BETWEEN p.joined_from AND p.joined_through)
                     OR EXISTS (
                       SELECT FROM billing_launch_promotion_target t
                        WHERE t.policy_version = :policyVersion AND t.approved_at <= :now
                          AND t.registration_authority = r.registration_authority
                          AND office_license_key(t.real_estate_license_number) = office_license_key(r.real_estate_license_number)))
                   AND NOT EXISTS (
                     SELECT FROM billing_launch_promotion_enrollment e WHERE e.office_id = o.id
                       OR (e.registration_authority, office_license_key(e.real_estate_license_number))
                        = (r.registration_authority, office_license_key(r.real_estate_license_number)))
                 ORDER BY r.reviewed_at, o.id
                 LIMIT 100
                """)
            .param("policyVersion", POLICY_VERSION)
            .param("now", Timestamp.from(now))
            .query(
                (rs, row) ->
                    new PendingOffice(rs.getLong("office_id"), instant(rs, "trial_ends_at")))
            .list();
    for (PendingOffice office : unrecorded) {
      observeVerifiedOffice(office.id(), office.legacyEndsAt());
    }
  }

  private Optional<VerifiedOffice> findVerifiedOffice(long officeId) {
    return jdbc.sql(
            """
            SELECT r.registration_authority, r.real_estate_license_number, r.reviewed_at,
                   COALESCE(bool_or(t.offer = 'INTERVIEW'), false) AS interview,
                   COALESCE(bool_or(t.offer = 'OUTREACH'), false) AS outreach
              FROM office_registration r
              LEFT JOIN billing_launch_promotion_target t
                ON t.policy_version = :policyVersion
               AND t.registration_authority = r.registration_authority
               AND office_license_key(t.real_estate_license_number) = office_license_key(r.real_estate_license_number)
               AND t.approved_at <= :now
             WHERE r.resulting_office_id = :officeId AND r.status = 'APPROVED'
               AND r.reviewed_at IS NOT NULL
             GROUP BY r.id
            """)
        .param("officeId", officeId)
        .param("policyVersion", POLICY_VERSION)
        .param("now", Timestamp.from(clock.instant()))
        .query(
            (rs, rowNum) ->
                new VerifiedOffice(
                    rs.getString("registration_authority"),
                    rs.getString("real_estate_license_number"),
                    rs.getTimestamp("reviewed_at").toInstant(),
                    rs.getBoolean("interview"),
                    rs.getBoolean("outreach")))
        .optional();
  }

  private Optional<StoredEnrollment> findStored(long officeId) {
    return jdbc.sql(
            """
            SELECT status, offer, policy_version, policy_revision_id, free_months,
                   joined_at, service_available_at,
                   starts_at, ends_at, verified_legacy_ends_at
              FROM billing_launch_promotion_enrollment
             WHERE office_id = :officeId
            """)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new StoredEnrollment(
                    new Enrollment(
                        Status.valueOf(rs.getString("status")),
                        Offer.valueOf(rs.getString("offer")),
                        rs.getString("policy_version"),
                        rs.getObject("policy_revision_id", Long.class),
                        rs.getInt("free_months"),
                        rs.getTimestamp("joined_at").toInstant(),
                        instant(rs, "service_available_at"),
                        instant(rs, "starts_at"),
                        instant(rs, "ends_at")),
                    instant(rs, "verified_legacy_ends_at")))
        .optional();
  }

  private Enrollment activateIfReady(long officeId, StoredEnrollment stored, Instant legacyEndsAt) {
    Enrollment enrollment = stored.enrollment();
    Instant now = clock.instant();
    if (!enabled
        || enrollment.status() != Status.PENDING
        || !POLICY_VERSION.equals(enrollment.policyVersion())
        || serviceAvailableAt == null
        || serviceAvailableAt.isAfter(now)
        || enrollment.joinedAt().isAfter(now)) {
      return enrollment;
    }

    Instant legacyFloor = laterOf(stored.legacyEndsAt(), legacyEndsAt);
    Instant startsAt = laterOf(enrollment.joinedAt(), serviceAvailableAt);
    Instant endsAt =
        laterOf(BillingPeriods.boundary(startsAt, enrollment.freeMonths()), legacyFloor);
    jdbc.sql(
            """
            UPDATE billing_launch_promotion_enrollment e
               SET status = 'ACTIVATED', verified_legacy_ends_at = :legacyEndsAt,
                   service_available_at = :availableAt, starts_at = :startsAt, ends_at = :endsAt,
                   activated_at = :now
             WHERE e.office_id = :officeId AND e.status = 'PENDING' AND e.offer = :offer
               AND EXISTS (SELECT FROM office_registration r
                            WHERE r.resulting_office_id = e.office_id AND r.status = 'APPROVED')
            """)
        .param("officeId", officeId)
        .param("offer", enrollment.offer().name())
        .param("legacyEndsAt", timestamp(legacyFloor))
        .param("availableAt", Timestamp.from(serviceAvailableAt))
        .param("startsAt", Timestamp.from(startsAt))
        .param("endsAt", Timestamp.from(endsAt))
        .param("now", Timestamp.from(now))
        .update();
    return findStored(officeId).orElseThrow().enrollment();
  }

  private static String reasonFor(Offer offer) {
    return switch (offer) {
      case NONE -> "OUTSIDE_GENERAL_WINDOW";
      case GENERAL -> "GENERAL_JOIN_WINDOW";
      case INTERVIEW -> "APPROVED_INTERVIEW";
      case OUTREACH -> "APPROVED_OUTREACH";
    };
  }

  private static Instant laterOf(Instant first, Instant second) {
    return first == null || (second != null && second.isAfter(first)) ? second : first;
  }

  private static Instant parseAvailability(String raw) {
    if (raw.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(raw.strip());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(
          "sairo.billing.launch-promotion-service-available-at must be an ISO-8601 instant");
    }
  }

  private static Timestamp timestamp(Instant instant) {
    return instant == null ? null : Timestamp.from(instant);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp timestamp = rs.getTimestamp(column);
    return timestamp == null ? null : timestamp.toInstant();
  }

  public enum Status {
    INELIGIBLE,
    PENDING,
    ACTIVATED
  }

  public record Enrollment(
      Status status,
      Offer offer,
      String policyVersion,
      Long policyRevisionId,
      int freeMonths,
      Instant joinedAt,
      Instant serviceAvailableAt,
      Instant startsAt,
      Instant endsAt) {}

  private record VerifiedOffice(
      String registrationAuthority,
      String realEstateLicenseNumber,
      Instant joinedAt,
      boolean interview,
      boolean outreach) {}

  private record StoredEnrollment(Enrollment enrollment, Instant legacyEndsAt) {}

  private record PendingOffice(long id, Instant legacyEndsAt) {}
}
