package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.office.service.MembershipInvitationProcessor;
import com.sairo.be.domain.office.service.MembershipInvitationRunner;
import com.sairo.be.domain.office.service.OfficeWithdrawalService;
import com.sairo.be.global.support.IndependentTransactions;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.office.private-invitations.enabled=true",
      "sairo.office.invitation-dispatch=sync"
    })
class InvitationRuntimeRoleIntegrationTest extends AuthIntegrationTestBase {

  private static final int MIGRATION = 158;
  private static final String TABLE = "public.office_membership_invitation";
  private static final String INVITE = "/api/offices/current/memberships/invite";
  private static final String INVITATIONS = "/api/offices/current/invitations";

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private IndependentTransactions independent;
  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private MembershipInvitationRepository invitations;
  @Autowired private MembershipInvitationProcessor processor;
  @Autowired private MembershipInvitationRunner runner;
  @Autowired private OfficeWithdrawalService withdrawalService;

  private DeployedRoles roles;
  private TestData.Staff owner;
  private Cookie ownerCookie;
  private AppUser invited;

  @BeforeEach
  void applyRoles() throws Exception {
    roles = new DeployedRoles(postgres, dataSource, independent);
    roles.apply();
    owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    ownerCookie = cookie(owner);
    invited = saveEmailUser("invited@example.com", "010-7500-0001");
  }

  @AfterEach
  void removeRoles() throws Exception {
    roles.remove();
  }

  private Cookie cookie(TestData.Staff staff) {
    return sessions.cookie(
        sessions.createMemberSession(staff.principal(), Instant.now(), Instant.now()));
  }

  private void invite(String email) throws Exception {
    mockMvc
        .perform(jsonPost(INVITE, "{\"email\":\"" + email + "\",\"role\":\"STAFF\"}", ownerCookie))
        .andExpect(status().isCreated());
  }

  private void waiting(String email, Instant now) {
    invitations.accept(
        owner.office().getId(),
        email,
        OfficeMembershipRole.AGENT,
        false,
        owner.membership().getId(),
        now,
        now.plus(7, ChronoUnit.DAYS));
  }

  private long count(String condition) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM office_membership_invitation WHERE " + condition, Long.class);
  }

  @Test
  void 검증_SQL은_표와_제약과_색인과_권한이_하나라도_다르면_거절한다() throws Exception {
    assertThat(roles.verified(MIGRATION)).isTrue();
    roles.rehearseRollback(MIGRATION);

    List<String> changes =
        new ArrayList<>(
            DeployedRoles.privilegeDrift(
                TABLE,
                List.of("SELECT", "INSERT", "UPDATE", "DELETE"),
                List.of("SELECT", "UPDATE", "DELETE")));
    changes.addAll(DeployedRoles.sequenceDrift(TABLE + "_id_seq"));
    String alter = "ALTER TABLE " + TABLE + " ";
    changes.addAll(
        List.of(
            alter + "ADD note text",
            alter + "ALTER attempts DROP DEFAULT",
            alter + "ALTER generation SET DEFAULT 2",
            alter + "ALTER expires_at DROP NOT NULL",
            alter + "ALTER role TYPE varchar(20)",
            alter + "ALTER id SET GENERATED ALWAYS",
            alter + "ADD CHECK (attempts < 9)",
            alter + "DROP CONSTRAINT office_membership_invitation_email_check",
            alter
                + "DROP CONSTRAINT office_membership_invitation_role_check, ADD CHECK (role IN"
                + " ('AGENT', 'DEPUTY', 'OWNER'))",
            alter + "DROP CONSTRAINT office_membership_invitation_membership_id_office_id_fkey",
            alter + "ADD FOREIGN KEY (office_id) REFERENCES public.office (id)",
            alter + "DROP CONSTRAINT office_membership_invitation_office_id_email_key",
            alter + "ENABLE ROW LEVEL SECURITY",
            "DROP INDEX public.ix_office_membership_invitation_due",
            "DROP INDEX public.ix_office_membership_invitation_due; CREATE INDEX"
                + " ix_office_membership_invitation_due ON "
                + TABLE
                + " (next_attempt_at)",
            "CREATE INDEX extra ON " + TABLE + " (email)"));
    roles.assertVerifyRejects(MIGRATION, changes);
  }

  @Test
  void 다른_사무소의_소속이나_없는_사무소를_가리키는_초대는_저장되지_않는다() {
    TestData.Staff other =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    waiting(invited.getEmail(), Instant.now());
    long office = owner.office().getId();
    long mine = owner.membership().getId();
    long theirs = other.membership().getId();
    long missing = Math.max(office, other.office().getId()) + 1000;

    for (String change :
        List.of(
            "invited_by_membership_id = " + theirs,
            "membership_id = " + theirs,
            "office_id = " + other.office().getId(),
            "office_id = " + missing,
            "office_id = " + missing + ", membership_id = " + mine)) {
      assertThatThrownBy(
              () -> jdbcTemplate.update("UPDATE office_membership_invitation SET " + change))
          .as(change)
          .isInstanceOf(DataIntegrityViolationException.class);
    }
    assertThat(count("office_id = " + office + " AND invited_by_membership_id = " + mine))
        .isEqualTo(1);
  }

  @Test
  void 회원_서버_권한으로_초대하고_보고_취소하고_탈퇴_때_지운다() throws Exception {
    roles.as(
        DeployedRoles.MEMBER,
        () -> {
          invite("unknown@example.com");
          invite(invited.getEmail());
          assertThat(count("processed_at IS NOT NULL")).isEqualTo(2);
          mockMvc
              .perform(get(INVITATIONS).cookie(ownerCookie))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.items.length()").value(2));
          long unknown =
              jdbcTemplate.queryForObject(
                  "SELECT id FROM office_membership_invitation WHERE email = 'unknown@example.com'",
                  Long.class);
          mockMvc
              .perform(jsonPost(INVITATIONS + "/" + unknown + "/cancel", "", ownerCookie))
              .andExpect(status().isOk());
          assertThat(count("cancelled_at IS NOT NULL")).isEqualTo(1);
          jdbcTemplate.update(
              "UPDATE office_membership SET invitation_accepted_at = now() WHERE user_id = ?",
              invited.getId());
          withdrawalService.releaseForWithdrawal(invited.getId(), Instant.now());
          assertThat(count("email = 'invited@example.com'")).isZero();
        });
    assertThatThrownBy(() -> roles.rehearseRollback(MIGRATION))
        .hasMessageContaining("preserve the schema");
    roles.remove();
    invite("after-roles@example.com");
    roles.apply();
  }

  @Test
  void 운영_서버_권한으로_밀린_초대를_보내고_기한이_지난_주소를_지운다() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    waiting(invited.getEmail(), now.minusSeconds(60));
    waiting("old@example.com", now.minus(60, ChronoUnit.DAYS));
    waiting("stuck@example.com", now.minusSeconds(60));
    jdbcTemplate.update(
        "UPDATE office_membership_invitation SET attempts = ? WHERE email = 'stuck@example.com'",
        MembershipInvitationRepository.MAX_ATTEMPTS);

    roles.as(
        DeployedRoles.OPERATOR,
        () -> {
          runner.runDue();
          assertThat(count("processed_at IS NOT NULL")).isEqualTo(3);
          assertThat(count("email = 'invited@example.com' AND membership_id IS NOT NULL"))
              .isEqualTo(1);
          assertThat(mailSender.sent())
              .filteredOn(mail -> mail.to().equals(invited.getEmail()))
              .hasSize(1);
          assertThat(
                  jdbcTemplate.queryForObject(
                      "SELECT count(*) FROM system_job_run WHERE job_name ="
                          + " 'membership-invitation' AND status = 'FAILED'",
                      Long.class))
              .isEqualTo(1);
          assertThat(processor.purge()).isEqualTo(1);
          assertThatThrownBy(() -> waiting("new@example.com", now))
              .isInstanceOf(DataAccessException.class);
        });
  }
}
