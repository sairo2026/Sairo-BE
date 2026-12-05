package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Decision;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Offer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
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
  private final boolean enabled;
  private final Instant serviceAvailableAt;

  public LaunchPromotionEnrollmentService(
      JdbcClient jdbc,
      Clock clock,
      @Value("${sairo.billing.launch-promotion-enabled:false}") boolean enabled,
      @Value("${sairo.billing.launch-promotion-service-available-at:}") String serviceAvailableAt) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.enabled = enabled;
    this.serviceAvailableAt = parseAvailability(serviceAvailableAt);
  }

  public boolean isEnabled() {
    return enabled;
  }

  /** Records eligibility at the initial office approval after the registration is persisted. */
  @Transactional
  public Optional<Enrollment> observeVerifiedOffice(
      long officeId, Instant joinedAt, Instant verifiedLegacyEndsAt) {
    if (!enabled || joinedAt == null) {
      return Optional.empty();
    }
    Optional<StoredEnrollment> existing = findStored(officeId);
    if (existing.isPresent()) {
      return Optional.of(activateIfReady(officeId, existing.get(), verifiedLegacyEndsAt));
    }

    Optional<VerifiedOffice> verified = findVerifiedOffice(officeId, joinedAt);
    if (verified.isEmpty()) {
      return Optional.empty();
    }
    VerifiedOffice office = verified.get();
    Offer offer =
        LaunchPromotionPolicy.evaluate(
                office.joinedAt(),
                office.interview(),
                office.outreach(),
                null,
                verifiedLegacyEndsAt)
            .offer();
    jdbc.sql(
            """
            INSERT INTO billing_launch_promotion_enrollment
                (office_id, registration_authority, real_estate_license_number, policy_version,
                 offer, reason, status, joined_at, verified_legacy_ends_at)
            VALUES (:officeId, :authority, :license, :policyVersion, :offer, :reason, :status,
                    :joinedAt, :legacyEndsAt)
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
        .update();
    return findStored(officeId)
        .map(stored -> activateIfReady(officeId, stored, verifiedLegacyEndsAt));
  }

  /** Looks up the recorded decision for a caller-authorized office. */
  @Transactional(readOnly = true)
  public Optional<Enrollment> findByOffice(long officeId) {
    return findStored(officeId).map(StoredEnrollment::enrollment);
  }

  /** Transitions a recorded pending benefit once the configured availability time has passed. */
  @Transactional
  public Optional<Enrollment> activatePending(long officeId, Instant verifiedLegacyEndsAt) {
    return findStored(officeId)
        .map(stored -> activateIfReady(officeId, stored, verifiedLegacyEndsAt));
  }

  private Optional<VerifiedOffice> findVerifiedOffice(long officeId, Instant joinedAt) {
    return jdbc.sql(
            """
            SELECT r.registration_authority, r.real_estate_license_number, r.reviewed_at,
                   COALESCE(bool_or(t.offer = 'INTERVIEW'), false) AS interview,
                   COALESCE(bool_or(t.offer = 'OUTREACH'), false) AS outreach
              FROM office_registration r
              LEFT JOIN billing_launch_promotion_target t
                ON t.policy_version = :policyVersion
               AND t.registration_authority = r.registration_authority
               AND t.real_estate_license_number = r.real_estate_license_number
               AND t.approved_at <= r.reviewed_at
             WHERE r.resulting_office_id = :officeId AND r.status = 'APPROVED'
               AND r.reviewed_at = :joinedAt
             GROUP BY r.id
            """)
        .param("officeId", officeId)
        .param("joinedAt", Timestamp.from(joinedAt))
        .param("policyVersion", POLICY_VERSION)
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
            SELECT status, offer, policy_version, joined_at, service_available_at,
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
    Decision decision =
        LaunchPromotionPolicy.evaluate(
            enrollment.joinedAt(),
            enrollment.offer() == Offer.INTERVIEW,
            enrollment.offer() == Offer.OUTREACH,
            serviceAvailableAt,
            legacyFloor);
    jdbc.sql(
            """
            UPDATE billing_launch_promotion_enrollment e
               SET status = 'ACTIVATED', verified_legacy_ends_at = :legacyEndsAt,
                   service_available_at = :availableAt, starts_at = :startsAt, ends_at = :endsAt,
                   activated_at = :now
             WHERE e.office_id = :officeId AND e.status = 'PENDING'
               AND EXISTS (SELECT FROM office_registration r
                            WHERE r.resulting_office_id = e.office_id AND r.status = 'APPROVED')
            """)
        .param("officeId", officeId)
        .param("legacyEndsAt", timestamp(legacyFloor))
        .param("availableAt", Timestamp.from(serviceAvailableAt))
        .param("startsAt", Timestamp.from(decision.startsAt()))
        .param("endsAt", Timestamp.from(decision.endsAt()))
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
}
