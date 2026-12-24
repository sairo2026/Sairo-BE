package com.sairo.be.demo.service;

import com.sairo.be.demo.repository.DemoIdentityRepository;
import com.sairo.be.demo.repository.DemoIdentityRepository.OfficeRow;
import com.sairo.be.demo.repository.DemoIdentityRepository.PolicyBase;
import com.sairo.be.domain.ops.service.TotpService;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("demo")
@Component
public class DemoIdentitySeeder {

  static final String CAMPAIGN_CODE = "DEMO_FREE_USE";
  static final String APPROVED_POLICY_EVIDENCE = "DEMO-POLICY-EXTEND-APPROVED";
  static final String PENDING_POLICY_EVIDENCE = "DEMO-POLICY-EXTEND-PENDING";
  private static final String POLICY_TARGET = "LAUNCH_PROMOTION_POLICY";
  private static final Duration TRIAL_REMAINING = Duration.ofDays(75);

  private record Member(
      DemoPersona persona, String name, String phone, StaffRole role, String qualification) {}

  private static final OfficeRow GAON =
      new OfficeRow(
          "가온 시연공인중개사사무소",
          "가상시 시연구청",
          "DEMO-GAON-0001",
          "9990000101",
          "시연 대표 김가온",
          "010-0000-0101",
          "가상시 시연구 가온로 101 시연빌딩 1층");

  private static final OfficeRow NARAE =
      new OfficeRow(
          "나래 시연부동산",
          "가상시 시연구청",
          "DEMO-NARAE-0001",
          "9990000201",
          "시연 대표 정나래",
          "010-0000-0201",
          "가상시 시연구 나래길 22 시연상가 102호");

  private static final Member[] GAON_MEMBERS = {
    new Member(DemoPersona.OWNER, "시연 대표 김가온", "010-0000-0101", StaffRole.OWNER, null),
    new Member(DemoPersona.AGENT, "시연 중개사 이하늘", "010-0000-0102", StaffRole.AGENT, "DEMO-Q-0102"),
    new Member(DemoPersona.AGENT2, "시연 중개사 박노을", "010-0000-0103", StaffRole.AGENT, "DEMO-Q-0103"),
    new Member(DemoPersona.ASSISTANT, "시연 직원 최새봄", "010-0000-0104", StaffRole.DEPUTY, null)
  };

  private static final Member[] NARAE_MEMBERS = {
    new Member(DemoPersona.PAID_OWNER, "시연 대표 정나래", "010-0000-0201", StaffRole.OWNER, null),
    new Member(
        DemoPersona.PAID_AGENT, "시연 중개사 한바다", "010-0000-0202", StaffRole.AGENT, "DEMO-Q-0202")
  };

  private final DemoIdentityRepository repository;
  private final TotpService totpService;
  private final TextCipher operatorCipher;
  private final TextCipher billingKeyCipher;
  private final String databaseMarker;

  public DemoIdentitySeeder(
      DemoIdentityRepository repository,
      TotpService totpService,
      TextCipher operatorCipher,
      @Qualifier("billingKeyCipher") TextCipher billingKeyCipher,
      @Value("${sairo.demo.database-marker:demo}") String databaseMarker) {
    this.repository = repository;
    this.totpService = totpService;
    this.operatorCipher = operatorCipher;
    this.billingKeyCipher = billingKeyCipher;
    this.databaseMarker = databaseMarker == null ? "" : databaseMarker.strip();
  }

  public DemoIdentity ensure(DemoTimeline time) {
    requireDemoDatabase();
    long ops = ensureOperator(DemoPersona.OPS, "시연 운영자(운영)", "OPS", time);
    long billing = ensureOperator(DemoPersona.BILLING, "시연 운영자(정산)", "BILLING", time);
    long campaign = ensureCampaign(ops, billing, time);

    DemoIdentity.Office gaon = ensureOffice(GAON, GAON_MEMBERS, 120, time);
    DemoIdentity.Office narae = ensureOffice(NARAE, NARAE_MEMBERS, 150, time);

    ensureTrial(gaon.officeId(), campaign, time);
    ensurePaid(narae.officeId(), time);
    ensurePolicyExamples(ops, billing, time);
    return new DemoIdentity(ops, billing, gaon, narae);
  }

  private void requireDemoDatabase() {
    if (databaseMarker.isEmpty()) {
      return;
    }
    String database = repository.currentDatabase();
    if (database == null || !database.toLowerCase(java.util.Locale.ROOT).contains(databaseMarker)) {
      throw new IllegalStateException(
          "demo seed refused: the connected database is not a demo database");
    }
  }

  public List<Long> existingOfficeIds() {
    List<Long> ids = new ArrayList<>();
    for (OfficeRow office : List.of(GAON, NARAE)) {
      repository.findOfficeId(office.authority(), office.licenseNumber()).ifPresent(ids::add);
    }
    return ids;
  }

  private long ensureOperator(DemoPersona persona, String name, String role, DemoTimeline time) {
    return repository
        .findOperatorId(persona.providerKey())
        .orElseGet(
            () ->
                repository.insertOperator(
                    persona.providerKey(),
                    name,
                    role,
                    operatorCipher.encrypt(totpService.newSecret()),
                    time.ago(Duration.ofDays(200))));
  }

  private long ensureCampaign(long ops, long billing, DemoTimeline time) {
    return repository
        .findCampaignId(CAMPAIGN_CODE)
        .orElseGet(
            () ->
                repository.insertCampaign(
                    CAMPAIGN_CODE,
                    "시연 무료 이용 캠페인",
                    time.ago(Duration.ofDays(180)),
                    time.now().plus(Duration.ofDays(3650)),
                    ops,
                    billing,
                    time.ago(Duration.ofDays(180))));
  }

  private DemoIdentity.Office ensureOffice(
      OfficeRow row, Member[] members, int ageDays, DemoTimeline time) {
    Instant createdAt = time.daysAgo(ageDays, 10, 0);
    Instant approvedAt = time.daysAgo(ageDays, 15, 0);
    Map<DemoPersona, Long> userIds = new EnumMap<>(DemoPersona.class);
    for (Member member : members) {
      userIds.put(member.persona(), ensureUser(member, createdAt.minus(Duration.ofDays(2)), time));
    }
    long ownerUserId = userIds.get(members[0].persona());
    long officeId =
        repository
            .findOfficeId(row.authority(), row.licenseNumber())
            .orElseGet(
                () -> {
                  long id = repository.insertOffice(row, approvedAt);
                  repository.insertApprovedRegistration(ownerUserId, id, createdAt, approvedAt);
                  return id;
                });

    Map<DemoPersona, DemoIdentity.Staff> staff = new EnumMap<>(DemoPersona.class);
    int order = 0;
    for (Member member : members) {
      long userId = userIds.get(member.persona());
      Instant joinedAt = approvedAt.plus(Duration.ofDays(order * 3L));
      long membershipId =
          repository
              .findApprovedMembershipId(officeId, userId)
              .orElseGet(() -> insertMembership(officeId, userId, member, joinedAt));
      staff.put(
          member.persona(),
          new DemoIdentity.Staff(userId, membershipId, member.name(), member.role()));
      order++;
    }
    return new DemoIdentity.Office(officeId, staff);
  }

  private long ensureUser(Member member, Instant createdAt, DemoTimeline time) {
    return repository
        .findUserId(member.persona().providerKey())
        .orElseGet(
            () -> {
              long id =
                  repository.insertUser(
                      member.persona().providerKey(),
                      member.persona().id() + "@demo.sairo.invalid",
                      member.phone(),
                      member.name(),
                      createdAt);
              repository.insertSignupTerms(id, time.now());
              return id;
            });
  }

  private long insertMembership(long officeId, long userId, Member member, Instant joinedAt) {
    boolean owner = member.role() == StaffRole.OWNER;
    long membershipId =
        repository.insertApprovedMembership(
            officeId,
            userId,
            member.role().name(),
            owner ? "REGISTRATION" : "REQUEST",
            member.qualification(),
            joinedAt.minus(Duration.ofHours(4)),
            joinedAt);
    if (!owner && (member.qualification() != null || member.role() == StaffRole.DEPUTY)) {
      repository.insertRoster(
          officeId,
          membershipId,
          member.name(),
          member.role().name(),
          TimeRules.displayDate(joinedAt));
    }
    return membershipId;
  }

  private void ensureTrial(long officeId, long campaignId, DemoTimeline time) {
    Instant endsAt = time.now().plus(TRIAL_REMAINING);
    if (repository.hasSubscription(officeId)) {
      repository.refreshTrialSubscription(officeId, endsAt, time.now());
      return;
    }
    Instant startedAt = time.daysAgo(120, 15, 0);
    repository.insertTrialSubscription(officeId, campaignId, startedAt, endsAt, startedAt);
  }

  private void ensurePaid(long officeId, DemoTimeline time) {
    Instant periodStart = time.at(-10, 0, 0);
    Instant periodEnd = time.at(time.day(-10).plusMonths(1), 0, 0);
    if (repository.hasSubscription(officeId)) {
      repository.refreshActiveSubscription(officeId, periodStart, periodEnd, time.now());
    } else {
      repository.insertActiveSubscription(
          officeId, periodStart, periodEnd, time.daysAgo(150, 15, 0));
    }
    if (!repository.hasBillingCustomer(officeId)) {
      repository.insertStubBillingCustomer(
          officeId,
          "demo-narae-" + officeId,
          billingKeyCipher.encrypt("demo-stub-billing-key-" + UUID.randomUUID()),
          "시연카드",
          "0000",
          StubPaymentGateway.MERCHANT_ID,
          StubPaymentGateway.CREDENTIAL_REF,
          time.daysAgo(150, 16, 0));
    }
  }

  private void ensurePolicyExamples(long ops, long billing, DemoTimeline time) {
    PolicyBase base = repository.findActiveSchedule().orElse(null);
    if (base == null) {
      return;
    }
    if (!repository.hasPolicyEvidence(APPROVED_POLICY_EVIDENCE)) {
      long id =
          repository.proposePolicy(
              ops,
              time.at(7, 0, 0),
              base,
              base.joinedThrough().plusDays(30),
              APPROVED_POLICY_EVIDENCE,
              "시연용 정책 연장 예시(승인 완료)");
      repository.insertAudit(
          ops, "LAUNCH_PROMOTION_POLICY_PROPOSED", POLICY_TARGET, id, time.hoursAgo(30));
      repository.approvePolicy(id, billing);
      repository.insertAudit(
          billing, "LAUNCH_PROMOTION_POLICY_APPROVED", POLICY_TARGET, id, time.hoursAgo(26));
    }
    if (!repository.hasPolicyEvidence(PENDING_POLICY_EVIDENCE)) {
      long id =
          repository.proposePolicy(
              ops,
              time.at(21, 0, 0),
              base,
              base.joinedThrough().plusDays(60),
              PENDING_POLICY_EVIDENCE,
              "시연용 정책 연장 예시(승인 대기)");
      repository.insertAudit(
          ops, "LAUNCH_PROMOTION_POLICY_PROPOSED", POLICY_TARGET, id, time.hoursAgo(3));
    }
  }
}
