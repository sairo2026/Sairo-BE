package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.office.service.MembershipInvitationRunner;
import com.sairo.be.domain.office.service.OfficeWithdrawalService;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
@TestPropertySource(properties = "sairo.office.private-invitations.enabled=true")
class OfficeInvitationConcurrencyIntegrationTest extends AuthIntegrationTestBase {

  private static final int ROUNDS = 5;
  private static final Duration WAIT = Duration.ofSeconds(20);

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private MembershipInvitationRepository invitations;
  @Autowired private MembershipInvitationRunner runner;
  @Autowired private OfficeWithdrawalService withdrawalService;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private OfficeMembershipLock officeLock;
  @MockitoSpyBean private StubMailSender stubMail;

  private TestData.Staff owner;
  private Cookie ownerCookie;

  @BeforeEach
  void setUp() {
    owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    ownerCookie =
        sessions.cookie(
            sessions.createMemberSession(owner.principal(), Instant.now(), Instant.now()));
  }

  private AppUser invitee(int number) {
    return saveEmailUser("invitee" + number + "@example.com", "010-7300-000" + number);
  }

  private int invite(String email) throws Exception {
    return status("/api/offices/current/memberships/invite", email, ownerCookie);
  }

  private int status(String url, String email, Cookie cookie) throws Exception {
    String body = email == null ? "{}" : "{\"email\":\"" + email + "\",\"role\":\"STAFF\"}";
    return mockMvc.perform(jsonPost(url, body, cookie)).andReturn().getResponse().getStatus();
  }

  private void processedInvitation(AppUser user) throws Exception {
    assertThat(invite(user.getEmail())).isEqualTo(201);
    await().atMost(WAIT).until(() -> settled(user));
  }

  private boolean settled(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT processed_at IS NOT NULL FROM office_membership_invitation WHERE email = ?",
        Boolean.class,
        user.getEmail());
  }

  private long id(String table, String column, Object value) {
    return jdbcTemplate.queryForObject(
        "SELECT id FROM " + table + " WHERE " + column + " = ?", Long.class, value);
  }

  private String cancelUrl(AppUser user) {
    return "/api/offices/current/invitations/"
        + id("office_membership_invitation", "email", user.getEmail())
        + "/cancel";
  }

  private int[] together(Callable<Integer> left, Callable<Integer> right) throws Exception {
    CyclicBarrier start = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first =
          pool.submit(
              () -> {
                start.await();
                return left.call();
              });
      var second =
          pool.submit(
              () -> {
                start.await();
                return right.call();
              });
      return new int[] {
        first.get(WAIT.toSeconds(), TimeUnit.SECONDS),
        second.get(WAIT.toSeconds(), TimeUnit.SECONDS)
      };
    }
  }

  private String membershipState(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT status || '/' || (invitation_accepted_at IS NOT NULL) FROM office_membership WHERE"
            + " user_id = ?",
        String.class,
        user.getId());
  }

  @Test
  void 메일_발송이_끝나지_않아도_초대_응답은_먼저_나간다() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(
            call -> {
              release.await(WAIT.toSeconds(), TimeUnit.SECONDS);
              return call.callRealMethod();
            })
        .when(stubMail)
        .send(any(MailMessage.class));
    AppUser user = invitee(1);
    try {
      assertThat(invite(user.getEmail())).isEqualTo(201);
      assertThat(settled(user)).isFalse();
      assertThat(stubMail.sent()).isEmpty();
    } finally {
      release.countDown();
    }
    await().atMost(WAIT).until(() -> settled(user));
    assertThat(stubMail.sent()).hasSize(1);
  }

  @Test
  void 처리하지_못하고_멈춘_초대는_예약_작업이_이어서_보낸다() {
    AppUser user = invitee(1);
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    invitations.accept(
        owner.office().getId(),
        user.getEmail(),
        OfficeMembershipRole.AGENT,
        true,
        owner.membership().getId(),
        now,
        now.plus(7, ChronoUnit.DAYS));

    runner.runDue();

    assertThat(settled(user)).isTrue();
    assertThat(membershipState(user)).isEqualTo("PENDING/false");
    assertThat(stubMail.sent()).hasSize(1);
  }

  @Test
  void 수락과_취소가_겹치면_하나만_이기고_소속과_초대가_같은_결과를_남긴다() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      AppUser user = invitee(round);
      processedInvitation(user);
      Cookie session = kakaoSessionFor(user);
      String accept =
          "/api/memberships/"
              + id("office_membership", "user_id", user.getId())
              + "/accept-invitation";
      String cancel = cancelUrl(user);

      int[] results =
          together(() -> status(accept, null, session), () -> status(cancel, null, ownerCookie));

      if (results[0] == 200) {
        assertThat(results[1]).isEqualTo(409);
        assertThat(membershipState(user)).isEqualTo("PENDING/true");
      } else {
        assertThat(results).containsExactly(409, 200);
        assertThat(membershipState(user)).isEqualTo("CANCELLED/false");
      }
    }
  }

  @Test
  void 대표가_아니게_되는_변경이_끝나기를_기다린_초대와_취소는_거절한다() throws Exception {
    AppUser invited = invitee(1);
    processedInvitation(invited);
    String cancel = cancelUrl(invited);
    AppUser late = invitee(2);

    assertThat(whileOwnerStepsDown(() -> invite(late.getEmail()))).isEqualTo(403);
    assertThat(whileOwnerStepsDown(() -> status(cancel, null, ownerCookie))).isEqualTo(403);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_invitation WHERE email = ?",
                Integer.class,
                late.getEmail()))
        .isZero();
    assertThat(membershipState(invited)).isEqualTo("PENDING/false");
  }

  private int whileOwnerStepsDown(Callable<Integer> request) throws Exception {
    long office = owner.office().getId();
    long membership = owner.membership().getId();
    jdbcTemplate.update("UPDATE office_membership SET role = 'OWNER' WHERE id = ?", membership);
    try (var pool = Executors.newSingleThreadExecutor()) {
      var waiting =
          new TransactionTemplate(transactions)
              .execute(
                  status -> {
                    officeLock.lockExclusive(office);
                    var submitted = pool.submit(request);
                    await().atMost(WAIT).until(this::someoneWaitsForAdvisoryLock);
                    jdbcTemplate.update(
                        "UPDATE office_membership SET role = 'AGENT' WHERE id = ?", membership);
                    return submitted;
                  });
      return waiting.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }
  }

  private boolean someoneWaitsForAdvisoryLock() {
    return jdbcTemplate.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM pg_locks l JOIN pg_database d ON d.oid = l.database WHERE"
            + " d.datname = current_database() AND l.locktype = 'advisory' AND NOT l.granted)",
        Boolean.class);
  }

  @Test
  void 탈퇴와_취소가_겹쳐도_서로_막히지_않는다() throws Exception {
    for (int round = 1; round <= ROUNDS; round++) {
      AppUser user = invitee(round);
      processedInvitation(user);
      String cancel = cancelUrl(user);

      int[] results =
          together(
              () -> {
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> {
                          withdrawalService.lockMembershipOffices(user.getId());
                          withdrawalService.releaseForWithdrawal(user.getId(), Instant.now());
                        });
                return 0;
              },
              () -> status(cancel, null, ownerCookie));

      assertThat(results).containsExactly(0, 200);
      assertThat(membershipState(user)).isEqualTo("CANCELLED/false");
    }
  }
}
