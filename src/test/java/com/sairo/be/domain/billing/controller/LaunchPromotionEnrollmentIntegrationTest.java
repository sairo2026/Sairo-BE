package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService.Status;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Offer;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class LaunchPromotionEnrollmentIntegrationTest extends OpsConsoleTestBase {

  private static final String TARGETS = "/api/ops/launch-promotion-targets";
  private static final String CURRENT = "/api/subscriptions/launch-promotion";
  private static final String EVIDENCE = "TEST-INTERVIEW-EVIDENCE";
  private static final String POLICY_VERSION = LaunchPromotionEnrollmentService.POLICY_VERSION;

  @Autowired private LaunchPromotionEnrollmentService enrollments;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;

  @DynamicPropertySource
  static void configurePendingEnrollment(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-promotion-enabled", () -> true);
    properties.add("sairo.billing.launch-promotion-service-available-at", () -> "");
    properties.add("sairo.billing.flat-rate-quote-acceptance-enabled", () -> true);
    properties.add("sairo.billing.launch-trial-entitlement-enabled", () -> true);
  }

  @Test
  void databaseRejectsUnapprovedTargetsAndGrantsForAnotherVerifiedOffice() {
    var owner = staff(OfficeMembershipRole.OWNER);
    var other = staff(OfficeMembershipRole.OWNER);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    Instant joinedAt = databaseNow().minusSeconds(60);
    recordVerifiedRegistration(owner, joinedAt);

    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                """
                INSERT INTO billing_launch_promotion_target
                    (policy_version, registration_authority, real_estate_license_number, offer,
                     evidence_reference, proposed_by_operator_id, approved_by_operator_id, approved_at)
                VALUES (?, ?, ?, 'INTERVIEW', ?, ?, ?, clock_timestamp())
                """,
                POLICY_VERSION,
                owner.office().getRegistrationAuthority(),
                owner.office().getRealEstateLicenseNumber(),
                EVIDENCE,
                proposer.id(),
                reviewer.id()),
        "23514",
        "launch promotion target must be proposed first");

    long targetId = insertProposedTarget(owner.office(), Offer.INTERVIEW, proposer.id());
    assertPostgresRejects(
        () -> insertInterviewEnrollment(owner.office().getId(), owner.office(), joinedAt),
        "23514",
        "special launch promotion target must be approved");
    approveTarget(targetId, reviewer.id());
    var recorded = enrollments.observeVerifiedOffice(owner.office().getId(), null).orElseThrow();
    assertThat(recorded.joinedAt()).isEqualTo(joinedAt);
    assertThat(recorded.offer()).isEqualTo(Offer.INTERVIEW);
    Instant otherJoinedAt = databaseNow();
    recordVerifiedRegistration(other, otherJoinedAt);
    assertPostgresRejects(
        () -> insertInterviewEnrollment(other.office().getId(), owner.office(), otherJoinedAt),
        "23514",
        "launch promotion requires verified office identity");
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isEqualTo(1);
  }

  @Test
  void enablingLaunchAfterRegistrationUsesTheOriginalApprovedJoin() {
    var owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    Instant joinedAt = Instant.parse("2026-12-06T15:10:00Z");
    Instant availableAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    var disabled =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(joinedAt, ZoneOffset.UTC), false, "");
    transactionTemplate.executeWithoutResult(
        tx -> assertThat(disabled.observeVerifiedOffice(officeId, null)).isEmpty());

    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(availableAt, ZoneOffset.UTC), true, availableAt.toString());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(availableAt));
    var enrollment = enrollments.findByOffice(officeId).orElseThrow();
    assertThat(enrollment.status()).isEqualTo(Status.ACTIVATED);
    assertThat(enrollment.offer()).isEqualTo(Offer.GENERAL);
    assertThat(enrollment.joinedAt()).isEqualTo(joinedAt);
    assertThat(enrollment.startsAt()).isEqualTo(availableAt);
    assertThat(enrollment.endsAt()).isEqualTo(BillingPeriods.boundary(availableAt, 3));
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(availableAt));
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isEqualTo(1);
  }

  @Test
  void anActivatedGeneralEnrollmentStaysActiveAfterTheGeneralPolicyIsPaused() {
    var owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    Instant joinedAt = Instant.parse("2026-12-06T15:10:00Z");
    Instant availableAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(availableAt, ZoneOffset.UTC), true, availableAt.toString());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(availableAt));
    var before = enrollments.findByOffice(officeId).orElseThrow();
    assertThat(before.status()).isEqualTo(Status.ACTIVATED);

    // 대표 지시로 일반 무료 혜택의 신규 발급을 중지해도 이미 활성화된 혜택은 그대로다.
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_promotion_policy_revision DISABLE TRIGGER USER");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_launch_promotion_policy_revision
              (action, effective_at, joined_from, joined_through, free_months, evidence_reference,
               proposed_at, approved_at)
          SELECT 'PAUSE', greatest(now(), effective_at + interval '1 millisecond'), joined_from,
                 joined_through, free_months, 'REPRESENTATIVE_DIRECTIVE_20261206', now(), now()
            FROM billing_launch_promotion_policy_revision WHERE id = 1
          """);
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_launch_promotion_policy_revision ENABLE TRIGGER USER");
    }
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(availableAt.plusSeconds(60)));

    var after = enrollments.findByOffice(officeId).orElseThrow();
    assertThat(after.status()).isEqualTo(Status.ACTIVATED);
    assertThat(after.offer()).isEqualTo(Offer.GENERAL);
    assertThat(after.startsAt()).isEqualTo(before.startsAt());
    assertThat(after.endsAt()).isEqualTo(before.endsAt());
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_enrollment WHERE office_id = ?"
                    + " AND status = 'ACTIVATED'",
                officeId))
        .isEqualTo(1);
  }

  @Test
  void generalWindowStopsAtTheApprovedCapacityAndTheDatabaseRejectsOverflow() {
    var proposer = operator("Capacity proposer", OperatorRole.OPS);
    var approver = operator("Capacity approver", OperatorRole.BILLING);
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_promotion_policy_revision DISABLE TRIGGER USER");
    long revisionId =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO billing_launch_promotion_policy_revision
                (action, effective_at, joined_from, joined_through, free_months, evidence_reference,
                 capacity, proposed_by_operator_id, proposed_at, approved_by_operator_id, approved_at)
            VALUES ('EXTEND', '2026-12-06 15:01:00+00', '2026-12-07', '2027-03-31', 3,
                    'TEST-CAPACITY', 1, ?, '2026-12-06 14:00:00+00', ?, '2026-12-06 14:30:00+00')
            RETURNING id
            """,
            Long.class,
            proposer.id(),
            approver.id());
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_promotion_policy_revision ENABLE TRIGGER USER");
    Instant joinedAt = Instant.parse("2026-12-06T15:10:00Z");
    var first = staff(OfficeMembershipRole.OWNER);
    var second = staff(OfficeMembershipRole.OWNER);
    recordVerifiedRegistration(first, joinedAt);
    recordVerifiedRegistration(second, joinedAt.plusSeconds(1));
    var third = staff(OfficeMembershipRole.OWNER);
    recordVerifiedRegistration(third, joinedAt.plusSeconds(2));

    transactionTemplate.executeWithoutResult(
        tx -> enrollments.observeVerifiedOffice(first.office().getId(), null));
    transactionTemplate.executeWithoutResult(
        tx -> enrollments.observeVerifiedOffice(second.office().getId(), null));

    assertThat(enrollments.findByOffice(first.office().getId()).orElseThrow().offer())
        .isEqualTo(Offer.GENERAL);
    assertThat(enrollments.findByOffice(second.office().getId()).orElseThrow().offer())
        .isEqualTo(Offer.NONE);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_enrollment"
                    + " WHERE policy_revision_id = ?",
                revisionId))
        .isEqualTo(1);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                """
                INSERT INTO billing_launch_promotion_enrollment
                    (office_id, registration_authority, real_estate_license_number, policy_version,
                     offer, reason, status, joined_at, policy_revision_id, free_months)
                SELECT o.id, o.registration_authority, o.real_estate_license_number, ?,
                       'GENERAL', 'OVERFLOW', 'PENDING', ?, ?, 3
                  FROM office o WHERE o.id = ?
                """,
                POLICY_VERSION,
                Timestamp.from(joinedAt.plusSeconds(2)),
                revisionId,
                third.office().getId()),
        "23514",
        "general enrollment requires an approved effective policy");
  }

  @Test
  void laterSpecialApprovalUpdatesPendingIneligibleAndCalculatedOffers() {
    var pendingOwner = staff(OfficeMembershipRole.OWNER);
    var outsideOwner = staff(OfficeMembershipRole.OWNER);
    var activeOwner = staff(OfficeMembershipRole.OWNER);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    Instant joinedAt = Instant.parse("2027-03-30T16:00:00Z");
    Instant outsideJoin = Instant.parse("2027-03-31T15:00:00Z");
    long pendingId = pendingOwner.office().getId();
    long outsideId = outsideOwner.office().getId();
    long activeId = activeOwner.office().getId();
    recordVerifiedRegistration(pendingOwner, joinedAt);
    recordVerifiedRegistration(activeOwner, joinedAt);
    recordVerifiedRegistration(outsideOwner, outsideJoin);
    assertThat(enrollments.observeVerifiedOffice(pendingId, null).orElseThrow().offer())
        .isEqualTo(Offer.GENERAL);
    assertThat(enrollments.observeVerifiedOffice(outsideId, null).orElseThrow().status())
        .isEqualTo(Status.INELIGIBLE);
    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(joinedAt, ZoneOffset.UTC), true, joinedAt.toString());
    var original =
        transactionTemplate.execute(
            tx -> ready.observeVerifiedOffice(activeId, null).orElseThrow());
    assertThat(original.endsAt()).isEqualTo(BillingPeriods.boundary(joinedAt, 3));

    approveTarget(
        insertProposedTarget(pendingOwner.office(), Offer.INTERVIEW, proposer.id()), reviewer.id());
    approveTarget(
        insertProposedTarget(outsideOwner.office(), Offer.OUTREACH, proposer.id()), reviewer.id());
    approveTarget(
        insertProposedTarget(activeOwner.office(), Offer.INTERVIEW, proposer.id()), reviewer.id());
    approveTarget(
        insertProposedTarget(activeOwner.office(), Offer.OUTREACH, proposer.id()), reviewer.id());

    assertThat(enrollments.findByOffice(pendingId).orElseThrow().offer())
        .isEqualTo(Offer.INTERVIEW);
    var formerIneligible = enrollments.findByOffice(outsideId).orElseThrow();
    assertThat(formerIneligible.status()).isEqualTo(Status.PENDING);
    assertThat(formerIneligible.offer()).isEqualTo(Offer.OUTREACH);
    assertThat(formerIneligible.joinedAt()).isEqualTo(outsideJoin);
    var revised = enrollments.findByOffice(activeId).orElseThrow();
    assertThat(revised.startsAt()).isEqualTo(original.startsAt());
    assertThat(revised.endsAt()).isEqualTo(BillingPeriods.boundary(joinedAt, 6));
    assertThat(revised.offer()).isEqualTo(Offer.INTERVIEW);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT initial_offer FROM billing_launch_promotion_enrollment WHERE office_id = ?",
                String.class,
                activeId))
        .isEqualTo("GENERAL");
  }

  @Test
  void 등록번호_표기가_달라도_특별_혜택_대상과_신청이_맞고_저장된_대상은_바뀌지_않는다() {
    var before = staff(OfficeMembershipRole.OWNER);
    var after = staff(OfficeMembershipRole.OWNER);
    var again = staff(OfficeMembershipRole.OWNER);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    Instant joinedAt = Instant.parse("2027-03-30T16:00:00Z");
    identify(before, "표기 시험구", "11110-2026-00001");
    identify(after, "표기 시험구", "11110-2026-00002");
    identify(again, "표기 시험구", "11110 - 2026-00001");
    for (var owner : new TestData.Staff[] {before, after, again}) {
      recordVerifiedRegistration(owner, joinedAt);
    }
    String targetSpelling = "11110 \u2013 2026 \u2013 00001";
    long target = insertProposedTarget("표기 시험구", targetSpelling, Offer.INTERVIEW, proposer.id());
    approveTarget(target, reviewer.id());

    var special = enrollments.observeVerifiedOffice(before.office().getId(), null).orElseThrow();
    assertThat(special.offer()).isEqualTo(Offer.INTERVIEW);
    assertThat(special.status()).isEqualTo(Status.PENDING);
    assertThat(storedLicense("billing_launch_promotion_target", "id", target))
        .isEqualTo(targetSpelling);
    assertThat(storedLicense("office", "id", before.office().getId()))
        .isEqualTo("11110-2026-00001");
    assertThat(enrollments.observeVerifiedOffice(again.office().getId(), null)).isEmpty();

    assertThat(
            enrollments.observeVerifiedOffice(after.office().getId(), null).orElseThrow().offer())
        .isEqualTo(Offer.GENERAL);
    approveTarget(
        insertProposedTarget(
            "표기 시험구", "11110\uFF0D2026\uFF0D00002", Offer.INTERVIEW, proposer.id()),
        reviewer.id());
    assertThat(enrollments.findByOffice(after.office().getId()).orElseThrow().offer())
        .isEqualTo(Offer.INTERVIEW);
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isEqualTo(2);
  }

  @Test
  void 표기만_다른_대상은_승인되기_전에는_특별_혜택이_되지_않는다() {
    var owner = staff(OfficeMembershipRole.OWNER);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    identify(owner, "표기 시험구", "11110-2026-00003");
    recordVerifiedRegistration(owner, Instant.parse("2027-03-30T16:00:00Z"));
    insertProposedTarget("표기 시험구", "11110\u20102026\u201000003", Offer.INTERVIEW, proposer.id());

    assertThat(
            enrollments.observeVerifiedOffice(owner.office().getId(), null).orElseThrow().offer())
        .isEqualTo(Offer.GENERAL);
  }

  private void identify(TestData.Staff owner, String authority, String license) {
    jdbcTemplate.update(
        "UPDATE office SET registration_authority = ?, real_estate_license_number = ? WHERE id ="
            + " ?",
        authority,
        license,
        owner.office().getId());
  }

  private String storedLicense(String table, String column, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT real_estate_license_number FROM " + table + " WHERE " + column + " = ?",
        String.class,
        id);
  }

  @Test
  void operatorApprovalRequiresStepUpSeparateActorsAndIndependentProof() throws Exception {
    var office = staff(OfficeMembershipRole.OWNER).office();
    var proposer = operator("Target proposer", OperatorRole.OPS, OperatorRole.BILLING);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    var anotherOperator = operator("Other operator", OperatorRole.OPS);
    var proposerSession = sessionOf(proposer);
    var reviewerSession = sessionOf(reviewer);
    var anotherSession = sessionOf(anotherOperator);
    String body = confirmation(office, EVIDENCE);

    assertError(post(TARGETS, body, reviewerSession), ErrorCode.FORBIDDEN);
    var proposal =
        post(TARGETS, body, proposerSession)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PROPOSED"))
            .andExpect(jsonPath("$.registrationAuthority").doesNotExist())
            .andExpect(jsonPath("$.realEstateLicenseNumber").doesNotExist())
            .andExpect(jsonPath("$.evidenceReference").doesNotExist())
            .andReturn();
    long targetId = json(proposal).get("id").asLong();
    String target = TARGETS + "/" + targetId;
    String approve = target + "/approve";

    assertError(mockMvc.perform(get(target).cookie(anotherSession)), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(get(target).cookie(reviewerSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PROPOSED"))
        .andExpect(jsonPath("$.evidenceReference").doesNotExist());
    stepUp(proposerSession);
    assertError(post(approve, body, proposerSession), ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertError(post(approve, body, reviewerSession), ErrorCode.STEP_UP_REQUIRED);
    stepUp(reviewerSession);
    assertError(
        post(approve, confirmation(office, "TEST-DIFFERENT-EVIDENCE"), reviewerSession),
        ErrorCode.APPROVAL_INVALIDATED);
    assertError(
        post(
            approve,
            body.replace(quote(office.getRealEstateLicenseNumber()), quote("OTHER-LICENSE")),
            reviewerSession),
        ErrorCode.APPROVAL_INVALIDATED);
    post(approve, body, reviewerSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.approvedAt").isNotEmpty())
        .andExpect(jsonPath("$.approvedByOperatorId").doesNotExist());
    assertError(post(approve, body, reviewerSession), ErrorCode.INVALID_TRANSITION);

    assertThat(
            count(
                """
                SELECT count(*) FROM ops_audit_log
                 WHERE target_type = 'LAUNCH_PROMOTION_TARGET' AND target_id = ? AND detail IS NULL
                   AND ((action_type = 'LAUNCH_PROMOTION_TARGET_PROPOSED' AND operator_account_id = ?)
                     OR (action_type = 'LAUNCH_PROMOTION_TARGET_APPROVED' AND operator_account_id = ?))
                """,
                targetId,
                proposer.id(),
                reviewer.id()))
        .isEqualTo(2);
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_launch_promotion_target SET evidence_reference = ? WHERE id = ?",
                "REPLACED-EVIDENCE",
                targetId),
        "55000",
        "only initial target approval is allowed");
  }

  @Test
  void retiredProposerRequiresCurrentOperatorReconfirmationAndIndependentApproval()
      throws Exception {
    var office = staff(OfficeMembershipRole.OWNER).office();
    var retired = operator("Original proposer", OperatorRole.OPS);
    var attestor = operator("Current proposer", OperatorRole.OPS, OperatorRole.BILLING);
    var reviewer = operator("Independent reviewer", OperatorRole.BILLING);
    var attestorSession = sessionOf(attestor);
    var reviewerSession = sessionOf(reviewer);
    stepUp(reviewerSession);
    long targetId = insertProposedTarget(office, Offer.INTERVIEW, retired.id());
    jdbcTemplate.update(
        "UPDATE operator_account SET status = 'DISABLED' WHERE id = ?", retired.id());

    String target = TARGETS + "/" + targetId;
    String body = confirmation(office, EVIDENCE);
    assertError(post(target + "/approve", body, reviewerSession), ErrorCode.APPROVAL_INVALIDATED);
    stepUp(attestorSession);
    assertError(
        post(target + "/reconfirm", confirmation(office, "TEST-WRONG-REFERENCE"), attestorSession),
        ErrorCode.APPROVAL_INVALIDATED);
    post(target + "/reconfirm", body, attestorSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PROPOSED"));
    assertError(post(target + "/reconfirm", body, attestorSession), ErrorCode.INVALID_TRANSITION);
    assertError(
        post(target + "/approve", body, attestorSession), ErrorCode.SELF_APPROVAL_FORBIDDEN);
    post(target + "/approve", body, reviewerSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(
            count(
                """
                SELECT count(*) FROM billing_launch_promotion_target
                 WHERE id = ? AND proposed_by_operator_id = ? AND approved_by_operator_id = ?
                """,
                targetId,
                retired.id(),
                reviewer.id()))
        .isEqualTo(1);
    assertThat(
            count(
                """
                SELECT count(*) FROM ops_audit_log
                 WHERE target_type = 'LAUNCH_PROMOTION_TARGET' AND target_id = ?
                   AND operator_account_id = ? AND action_type = 'LAUNCH_PROMOTION_TARGET_RECONFIRMED'
                """,
                targetId,
                attestor.id()))
        .isEqualTo(1);
  }

  @Test
  void ownerReadsOnlyOwnEnrollmentAndDueActivationPreservesLegacyFloor() throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    var anotherOwner = staff(OfficeMembershipRole.OWNER);
    var agent = staff(OfficeMembershipRole.AGENT);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    long officeId = owner.office().getId();
    approveTarget(
        insertProposedTarget(owner.office(), Offer.OUTREACH, proposer.id()), reviewer.id());
    approveTarget(
        insertProposedTarget(owner.office(), Offer.INTERVIEW, proposer.id()), reviewer.id());

    assertThat(enrollments.observeVerifiedOffice(officeId, null)).isEmpty();
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    Instant legacyFloor = BillingPeriods.boundary(joinedAt, 9);
    var pending = enrollments.observeVerifiedOffice(officeId, legacyFloor).orElseThrow();
    assertThat(pending.status()).isEqualTo(Status.PENDING);
    assertThat(pending.offer()).isEqualTo(Offer.INTERVIEW);
    assertThat(pending.joinedAt()).isEqualTo(joinedAt);

    var ownerSession = memberSession(owner);
    mockMvc
        .perform(get(CURRENT).cookie(ownerSession))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.eligibility.status").value("AWAITING_AVAILABILITY"))
        .andExpect(jsonPath("$.eligibility.freeMonths").value(6))
        .andExpect(jsonPath("$.eligibility.serviceAvailableAt").doesNotExist())
        .andExpect(jsonPath("$.eligibility.eligibleStartsAt").doesNotExist())
        .andExpect(jsonPath("$.eligibility.eligibleEndsAt").doesNotExist());
    mockMvc
        .perform(
            get(CURRENT)
                .param("officeId", Long.toString(officeId))
                .cookie(memberSession(anotherOwner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.eligibility").doesNotExist());
    assertError(mockMvc.perform(get(CURRENT).cookie(memberSession(agent))), ErrorCode.FORBIDDEN);

    Instant availableAt = joinedAt.plusSeconds(60);
    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(availableAt, ZoneOffset.UTC), true, availableAt.toString());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(availableAt.minusSeconds(1)));
    assertThat(enrollments.findByOffice(officeId)).contains(pending);
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(availableAt));
    var active = enrollments.findByOffice(officeId).orElseThrow();
    assertThat(active.status()).isEqualTo(Status.ACTIVATED);
    assertThat(active.startsAt()).isEqualTo(availableAt);
    assertThat(active.endsAt()).isEqualTo(legacyFloor);
    mockMvc
        .perform(get(CURRENT).cookie(ownerSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.eligibility.status").value("PERIOD_CALCULATED"))
        .andExpect(jsonPath("$.currentTrialEndsAt").doesNotExist());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(availableAt.plusSeconds(1)));
    assertThat(enrollments.findByOffice(officeId)).contains(active);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_launch_promotion_enrollment SET ends_at = ends_at + interval '1"
                    + " day' WHERE office_id = ?",
                officeId),
        "55000",
        "only initial launch promotion activation is allowed");
    assertThat(count("SELECT count(*) FROM subscription")).isZero();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
  }

  @Test
  void ownerAppliesOneZeroChargeTrialWithTheAgreedCapacity() throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    var other = staff(OfficeMembershipRole.OWNER);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    approveTarget(
        insertProposedTarget(owner.office(), Offer.OUTREACH, proposer.id()), reviewer.id());
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    long officeId = owner.office().getId();
    var fixture = new BillingFixtures(jdbcTemplate);
    long subscriptionId =
        fixture.subscription(officeId).status("PRE_PAYMENT").prePaymentSince(joinedAt).insert();
    fixture.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT 'PERSONAL', 1, 1, 39000, true, 1000, terms_code, terms_version, content_hash,
               greatest(effective_at, now() - interval '1 minute'), 'QA-PRICE'
          FROM terms_catalog WHERE terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
    jdbcTemplate.update(
        """
        INSERT INTO promotion_campaign
            (name, code, application_starts_at, application_ends_at, free_months, status,
             created_by_operator_id, activated_by_operator_id, self_redeemable)
        VALUES ('QA release benefit', 'LAUNCH_DEC_2026_OUTREACH',
                now() - interval '2 days', now() - interval '1 day',
                3, 'ACTIVE', ?, ?, false)
        """,
        proposer.id(),
        reviewer.id());
    assertThat(enrollments.observeVerifiedOffice(officeId, null)).isPresent();
    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(joinedAt, ZoneOffset.UTC), true, joinedAt.toString());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(joinedAt));

    var session = memberSession(owner);
    String quotes = "/api/subscriptions/flat-rate-quotes";
    var quoteBody =
        json(
            post(quotes, "{\"planCode\":\"PERSONAL\"}", session)
                .andExpect(status().isCreated())
                .andReturn());
    String quoteId = quoteBody.get("quoteId").asString();
    String acceptBody =
        """
        {"totalAmountWon":39000,"termsVersion":%s,"termsContentHash":%s,"agreed":true}
        """
            .formatted(
                quote(quoteBody.get("termsVersion").asString()),
                quote(quoteBody.get("termsContentHash").asString()));
    mockMvc
        .perform(get(CURRENT).param("quoteId", quoteId).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.application.enabled").value(true))
        .andExpect(jsonPath("$.application.canApply").value(false))
        .andExpect(jsonPath("$.application.issuedTrial").doesNotExist());
    post(quotes + "/" + quoteId + "/accept", acceptBody, session).andExpect(status().isOk());
    mockMvc
        .perform(get(CURRENT).param("quoteId", quoteId).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.application.canApply").value(true));
    mockMvc
        .perform(get(CURRENT).param("quoteId", quoteId).cookie(memberSession(other)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.application.canApply").value(false))
        .andExpect(jsonPath("$.application.issuedTrial").doesNotExist());
    String apply = CURRENT + "/apply";
    String body = "{\"quoteId\":" + quote(quoteId) + "}";
    assertError(post(apply, body, memberSession(other)), ErrorCode.RESOURCE_NOT_FOUND);
    post(apply, body, session)
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.monthlyAmountWon").value(39000))
        .andExpect(jsonPath("$.chargedAmountWon").value(0))
        .andExpect(jsonPath("$.memberLimit").value(1));
    post(apply, body, session).andExpect(status().isOk());
    mockMvc
        .perform(get(CURRENT).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.application.canApply").value(false))
        .andExpect(jsonPath("$.application.issuedTrial.status").value("ACTIVE"))
        .andExpect(jsonPath("$.application.issuedTrial.planCode").value("PERSONAL"))
        .andExpect(jsonPath("$.application.issuedTrial.memberLimit").value(1))
        .andExpect(jsonPath("$.application.issuedTrial.quoteId").doesNotExist());
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_trial_entitlement WHERE office_id = ?",
                officeId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_office_seat_term WHERE office_id = ? AND member_limit"
                    + " = 1",
                officeId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM promotion_period WHERE office_id = ? AND charged_amount = 0"
                    + " AND list_amount = 39000 AND plan_snapshot = 'PERSONAL'",
                officeId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'TRIAL'",
                subscriptionId))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
    assertThat(count("SELECT count(*) FROM subscription_purchase_consent")).isZero();
    approveTarget(
        insertProposedTarget(owner.office(), Offer.INTERVIEW, proposer.id()), reviewer.id());
    Instant revisedEnd = BillingPeriods.boundary(joinedAt, 6);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT trial_ends_at FROM subscription WHERE id = ?",
                Timestamp.class,
                subscriptionId))
        .isEqualTo(Timestamp.from(revisedEnd));
    assertThat(
            jdbcTemplate.queryForObject(
                """
                SELECT g.free_ends_at > e.ends_at
                  FROM billing_launch_trial_entitlement e JOIN promotion_grant g ON g.id = e.grant_id
                 WHERE e.office_id = ?
                """,
                Boolean.class,
                officeId))
        .isTrue();
    assertThat(count("SELECT count(*) FROM promotion_grant WHERE office_id = ?", officeId))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertError(
        mockMvc.perform(get("/api/subscriptions/purchase-consent/preview").cookie(session)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "INSERT INTO billing_invoice (office_id, subscription_id) VALUES (?, ?)",
                officeId,
                subscriptionId),
        "55000",
        "launch trial requires a separate paid transition");

    long grantId =
        jdbcTemplate.queryForObject(
            "SELECT grant_id FROM billing_launch_trial_entitlement WHERE office_id = ?",
            Long.class,
            officeId);
    var reviewerSession = sessionOf(reviewer);
    stepUp(reviewerSession);
    assertError(
        post("/api/ops/promotions/grants/" + grantId + "/revoke", "{}", reviewerSession),
        ErrorCode.INVALID_TRANSITION);
    jdbcTemplate.update(
        "UPDATE promotion_grant SET status = 'CONVERSION_PENDING' WHERE id = ?", grantId);
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'PRE_PAYMENT', pre_payment_since = now() WHERE id = ?",
        subscriptionId);
    long ordinaryCampaign =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO promotion_campaign
                (name, code, application_starts_at, application_ends_at, free_months, status,
                 created_by_operator_id, activated_by_operator_id, self_redeemable)
            VALUES ('QA ordinary benefit', 'QA-ORDINARY-CAMPAIGN',
                    now() - interval '1 day', now() + interval '1 day',
                    3, 'ACTIVE', ?, ?, false)
            RETURNING id
            """,
            Long.class,
            proposer.id(),
            reviewer.id());
    assertError(
        post(
            "/api/ops/promotions/campaigns/" + ordinaryCampaign + "/grants",
            "{\"officeId\":" + officeId + "}",
            reviewerSession),
        ErrorCode.INVALID_TRANSITION);
    assertPostgresRejects(
        () -> jdbcTemplate.update("INSERT INTO promotion_grant (office_id) VALUES (?)", officeId),
        "55000",
        "launch trial grant cannot be replaced");
    assertThat(count("SELECT count(*) FROM promotion_grant WHERE office_id = ?", officeId))
        .isEqualTo(1);
  }

  @Test
  void 무료_개월_수를_생략한_이전_앱의_기록은_대상별로_채워지고_맞는_일반_정책이_없으면_거부된다() {
    var proposer = operator("Legacy proposer", OperatorRole.OPS);
    var reviewer = operator("Legacy reviewer", OperatorRole.BILLING);
    var interview = staff(OfficeMembershipRole.OWNER);
    var outreach = staff(OfficeMembershipRole.OWNER);
    var none = staff(OfficeMembershipRole.OWNER);
    var general = staff(OfficeMembershipRole.OWNER);
    var afterWindow = staff(OfficeMembershipRole.OWNER);
    Instant inWindow = Instant.parse("2026-12-07T01:00:00Z");
    Instant beforeWindow = Instant.parse("2026-12-01T01:00:00Z");
    Instant outsideWindow = Instant.parse("2027-04-05T01:00:00Z");
    recordVerifiedRegistration(interview, inWindow);
    recordVerifiedRegistration(outreach, inWindow);
    recordVerifiedRegistration(none, beforeWindow);
    recordVerifiedRegistration(general, inWindow);
    recordVerifiedRegistration(afterWindow, outsideWindow);
    approveTarget(
        insertProposedTarget(interview.office(), Offer.INTERVIEW, proposer.id()), reviewer.id());
    approveTarget(
        insertProposedTarget(outreach.office(), Offer.OUTREACH, proposer.id()), reviewer.id());

    insertWithoutPolicySnapshot(interview, "INTERVIEW", "APPROVED_INTERVIEW", "PENDING", inWindow);
    insertWithoutPolicySnapshot(outreach, "OUTREACH", "APPROVED_OUTREACH", "PENDING", inWindow);
    insertWithoutPolicySnapshot(none, "NONE", "OUTSIDE_GENERAL_WINDOW", "INELIGIBLE", beforeWindow);
    insertWithoutPolicySnapshot(general, "GENERAL", "GENERAL_JOIN_WINDOW", "PENDING", inWindow);

    long initialRevision =
        count(
            "SELECT id FROM billing_launch_promotion_policy_revision"
                + " WHERE evidence_reference = 'INITIAL_RELEASE_POLICY'");
    assertSnapshot(interview, "INTERVIEW", 6, null);
    assertSnapshot(outreach, "OUTREACH", 3, null);
    assertSnapshot(none, "NONE", 0, null);
    assertSnapshot(general, "GENERAL", 3, initialRevision);
    assertPostgresRejects(
        () ->
            insertWithoutPolicySnapshot(
                afterWindow, "GENERAL", "GENERAL_JOIN_WINDOW", "PENDING", outsideWindow),
        "23514",
        "general enrollment requires an approved effective policy");
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_enrollment WHERE office_id = ?",
                afterWindow.office().getId()))
        .isZero();
  }

  private void insertWithoutPolicySnapshot(
      TestData.Staff owner, String offer, String reason, String status, Instant joinedAt) {
    jdbcTemplate.update(
        """
        INSERT INTO billing_launch_promotion_enrollment
            (office_id, registration_authority, real_estate_license_number, policy_version,
             offer, reason, status, joined_at, verified_legacy_ends_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL)
        """,
        owner.office().getId(),
        owner.office().getRegistrationAuthority(),
        owner.office().getRealEstateLicenseNumber(),
        POLICY_VERSION,
        offer,
        reason,
        status,
        Timestamp.from(joinedAt));
  }

  private void assertSnapshot(
      TestData.Staff owner, String offer, int freeMonths, Long policyRevisionId) {
    var row =
        jdbcTemplate.queryForMap(
            "SELECT offer, free_months, policy_revision_id FROM billing_launch_promotion_enrollment"
                + " WHERE office_id = ?",
            owner.office().getId());
    assertThat(row.get("offer")).isEqualTo(offer);
    assertThat(row.get("free_months")).isEqualTo(freeMonths);
    assertThat(row.get("policy_revision_id")).isEqualTo(policyRevisionId);
  }

  private Instant databaseNow() {
    return jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
  }

  private void recordVerifiedRegistration(TestData.Staff owner, Instant joinedAt) {
    jdbcTemplate.update(
        """
        INSERT INTO office_registration
            (applicant_user_id, entity_type, registration_authority, real_estate_license_number,
             business_registration_number, requested_office_name, requested_representative_name,
             requested_representative_phone, requested_address, applicant_registration_relation,
             status, resulting_office_id, reviewed_at)
        SELECT ?, entity_type, registration_authority, real_estate_license_number,
               business_registration_number, name, representative_name, representative_phone,
               address, 'OWNER', 'APPROVED', id, ?
          FROM office WHERE id = ?
        """,
        owner.user().getId(),
        Timestamp.from(joinedAt),
        owner.office().getId());
  }

  private long insertProposedTarget(Office office, Offer offer, long proposerId) {
    return insertProposedTarget(
        office.getRegistrationAuthority(), office.getRealEstateLicenseNumber(), offer, proposerId);
  }

  private long insertProposedTarget(
      String authority, String license, Offer offer, long proposerId) {
    return jdbcTemplate.queryForObject(
        """
        INSERT INTO billing_launch_promotion_target
            (policy_version, registration_authority, real_estate_license_number, offer,
             evidence_reference, proposed_by_operator_id)
        VALUES (?, ?, ?, ?, ?, ?) RETURNING id
        """,
        Long.class,
        POLICY_VERSION,
        authority,
        license,
        offer.name(),
        EVIDENCE,
        proposerId);
  }

  private void approveTarget(long targetId, long reviewerId) {
    jdbcTemplate.update(
        "UPDATE billing_launch_promotion_target SET approved_by_operator_id = ? WHERE id = ?",
        reviewerId,
        targetId);
  }

  private void insertInterviewEnrollment(long officeId, Office identity, Instant joinedAt) {
    jdbcTemplate.update(
        """
        INSERT INTO billing_launch_promotion_enrollment
            (office_id, registration_authority, real_estate_license_number, policy_version,
             offer, reason, status, joined_at)
        VALUES (?, ?, ?, ?, 'INTERVIEW', 'APPROVED_INTERVIEW', 'PENDING', ?)
        """,
        officeId,
        identity.getRegistrationAuthority(),
        identity.getRealEstateLicenseNumber(),
        POLICY_VERSION,
        Timestamp.from(joinedAt));
  }

  private static String confirmation(Office office, String evidence) {
    return """
    {"registrationAuthority":%s,"realEstateLicenseNumber":%s,"offer":"INTERVIEW","evidenceReference":%s}
    """
        .formatted(
            quote(office.getRegistrationAuthority()),
            quote(office.getRealEstateLicenseNumber()),
            quote(evidence));
  }

  private static void assertPostgresRejects(
      ThrowingCallable operation, String sqlState, String message) {
    assertThatThrownBy(operation)
        .rootCause()
        .isInstanceOfSatisfying(
            SQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo(sqlState);
              assertThat(failure.getMessage()).contains(message);
            });
  }
}
