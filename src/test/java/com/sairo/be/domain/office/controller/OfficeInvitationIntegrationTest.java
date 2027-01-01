package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository;
import com.sairo.be.domain.office.repository.MembershipInvitationRepository.Ref;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.office.service.InternalTestOfficeMembers;
import com.sairo.be.domain.office.service.MembershipInvitationProcessor;
import com.sairo.be.domain.office.service.MembershipInvitationRunner;
import com.sairo.be.domain.office.service.OfficeWithdrawalService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.office.private-invitations.enabled=true",
      "sairo.office.invitation-dispatch=sync"
    })
class OfficeInvitationIntegrationTest extends AuthIntegrationTestBase {

  private static final String INVITE = "/api/offices/current/memberships/invite";
  private static final String INVITATIONS = "/api/offices/current/invitations";
  private static final String UNKNOWN = "unknown@example.com";

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private MembershipInvitationRepository invitations;
  @Autowired private MembershipInvitationProcessor processor;
  @Autowired private MembershipInvitationRunner runner;
  @Autowired private OfficeWithdrawalService withdrawalService;
  @MockitoSpyBean private InternalTestOfficeMembers internalTestOffices;
  @MockitoSpyBean private StubMailSender stubMail;

  private TestData.Staff owner;
  private Cookie ownerCookie;
  private AppUser free;

  @BeforeEach
  void setUp() {
    owner = data().approvedStaff(OfficeMembershipRole.OWNER);
    ownerCookie = cookieOf(owner);
    free = saveEmailUser("free@example.com", "010-7100-0001");
  }

  private TestData data() {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository);
  }

  private Cookie cookieOf(TestData.Staff staff) {
    return sessions.cookie(
        sessions.createMemberSession(staff.principal(), Instant.now(), Instant.now()));
  }

  private AppUser memberElsewhere() {
    AppUser user = saveEmailUser("elsewhere@example.com", "010-7100-0002");
    TestData.Staff other = data().approvedStaff(OfficeMembershipRole.OWNER);
    data().approvedStaffIn(other.office(), user, OfficeMembershipRole.AGENT);
    return user;
  }

  private ResultActions invite(String email) throws Exception {
    return mockMvc.perform(
        jsonPost(INVITE, "{\"email\":\"" + email + "\",\"role\":\"STAFF\"}", ownerCookie));
  }

  private ResultActions list(Cookie cookie) throws Exception {
    return mockMvc.perform(get(INVITATIONS).cookie(cookie));
  }

  private long invitationId(String email) {
    return jdbcTemplate.queryForObject(
        "SELECT id FROM office_membership_invitation WHERE email = ?", Long.class, email);
  }

  private long mailsTo(String email) {
    return mailSender.sent().stream().filter(mail -> mail.to().equals(email)).count();
  }

  private long invitedMemberships(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM office_membership WHERE user_id = ? AND request_source = 'INVITE'",
        Long.class,
        user.getId());
  }

  private static String withoutTimesAndId(String body) {
    return body.replaceAll(
            "\"(expiresAt|createdAt|updatedAt|requestedAt)\":\"[^\"]+\"", "\"$1\":\"\"")
        .replaceAll("\"invitationId\":\\d+", "\"invitationId\":0")
        .replaceAll("[a-z]+@example\\.com", "address");
  }

  @Test
  void 미가입_초대가능_타사무소_소속은_접수와_목록과_취소_응답이_모두_같다() throws Exception {
    AppUser elsewhere = memberElsewhere();
    List<String> emails = List.of(UNKNOWN, free.getEmail(), elsewhere.getEmail());
    var accepted = new java.util.ArrayList<String>();
    for (String email : emails) {
      accepted.add(
          withoutTimesAndId(
              invite(email)
                  .andExpect(status().isCreated())
                  .andExpect(jsonPath("$.membershipId").value(0))
                  .andExpect(jsonPath("$.status").value("PENDING"))
                  .andReturn()
                  .getResponse()
                  .getContentAsString()));
    }
    assertThat(accepted).hasSize(3);
    assertThat(java.util.Set.copyOf(accepted)).hasSize(1);
    assertThat(invitedMemberships(free)).isEqualTo(1);
    assertThat(invitedMemberships(elsewhere)).isZero();

    var items =
        AuthFlowSupport.json(list(ownerCookie).andExpect(status().isOk()).andReturn()).get("items");
    assertThat(items.size()).isEqualTo(3);
    var listed = new java.util.HashSet<String>();
    for (var item : items) {
      listed.add(withoutTimesAndId(item.toString()));
    }
    assertThat(listed).hasSize(1);
    assertThat(listed.iterator().next()).contains("SENT");

    var cancelled = new java.util.HashSet<String>();
    for (String email : emails) {
      for (int i = 0; i < 2; i++) {
        cancelled.add(
            withoutTimesAndId(
                mockMvc
                    .perform(
                        jsonPost(
                            INVITATIONS + "/" + invitationId(email) + "/cancel", "", ownerCookie))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString()));
      }
    }
    assertThat(cancelled).hasSize(1);
    assertThat(cancelled.iterator().next()).contains("CANCELLED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE user_id = ?",
                String.class,
                free.getId()))
        .isEqualTo("CANCELLED");
  }

  @Test
  void 결과는_초대받은_사람의_메일에서만_갈리고_미가입_주소에는_보내지_않는다() throws Exception {
    AppUser elsewhere = memberElsewhere();
    invite(UNKNOWN).andExpect(status().isCreated());
    invite(free.getEmail()).andExpect(status().isCreated());
    invite(elsewhere.getEmail()).andExpect(status().isCreated());

    assertThat(mailsTo(UNKNOWN)).isZero();
    assertThat(mailsTo(free.getEmail())).isEqualTo(1);
    assertThat(mailSender.sent())
        .filteredOn(mail -> mail.to().equals(elsewhere.getEmail()))
        .singleElement()
        .satisfies(mail -> assertThat(mail.subject()).contains("지금은 받을 수 없습니다"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE recipient_user_id = ?",
                Long.class,
                elsewhere.getId()))
        .isZero();
  }

  @Test
  void 수락하면_대표가_목록에서_확인하고_더는_취소할_수_없다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    long membership =
        jdbcTemplate.queryForObject(
            "SELECT id FROM office_membership WHERE user_id = ?", Long.class, free.getId());
    mockMvc
        .perform(
            jsonPost(
                "/api/memberships/" + membership + "/accept-invitation",
                "{}",
                kakaoSessionFor(free)))
        .andExpect(status().isOk());

    list(ownerCookie)
        .andExpect(jsonPath("$.items[0].email").value(free.getEmail()))
        .andExpect(jsonPath("$.items[0].status").value("ACCEPTED"));
    assertError(
        mockMvc.perform(
            jsonPost(
                INVITATIONS + "/" + invitationId(free.getEmail()) + "/cancel", "", ownerCookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 같은_주소로_다시_부르면_번호와_소속은_그대로고_기한과_메일만_새로_나간다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    long first = invitationId(free.getEmail());
    jdbcTemplate.update(
        "UPDATE office_membership SET invitation_expires_at = now() + interval '1 hour' WHERE"
            + " user_id = ?",
        free.getId());

    invite(free.getEmail().toUpperCase(java.util.Locale.ROOT))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.invitationId").value(first));

    assertThat(invitedMemberships(free)).isEqualTo(1);
    assertThat(mailsTo(free.getEmail())).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT invitation_expires_at > now() + interval '6 days' FROM office_membership"
                    + " WHERE user_id = ?",
                Boolean.class,
                free.getId()))
        .isTrue();
  }

  @Test
  void 횟수_제한도_가입_여부와_무관하게_같은_번째에_막힌다() throws Exception {
    for (String email : List.of(UNKNOWN, free.getEmail())) {
      for (int i = 0; i < 5; i++) {
        invite(email).andExpect(status().isCreated());
      }
      assertError(invite(email), ErrorCode.RATE_LIMITED)
          .andExpect(jsonPath("$.retryAfterSeconds").isNumber());
    }
  }

  @Test
  void 다른_사무소와_직원과_비로그인은_초대_목록과_취소를_쓸_수_없다() throws Exception {
    invite(UNKNOWN).andExpect(status().isCreated());
    String cancel = INVITATIONS + "/" + invitationId(UNKNOWN) + "/cancel";
    Cookie otherOwner = cookieOf(data().approvedStaff(OfficeMembershipRole.OWNER));
    list(otherOwner).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
    assertError(mockMvc.perform(jsonPost(cancel, "", otherOwner)), ErrorCode.RESOURCE_NOT_FOUND);
    AppUser colleague = saveEmailUser("colleague@example.com", "010-7100-0003");
    Cookie agent =
        cookieOf(data().approvedStaffIn(owner.office(), colleague, OfficeMembershipRole.AGENT));
    assertError(list(agent), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(jsonPost(cancel, "", agent)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(get(INVITATIONS)), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 목록은_최신순으로_나눠_주고_잘못된_크기는_400이다() throws Exception {
    for (String name : List.of("a", "b", "c")) {
      invite(name + "@example.com").andExpect(status().isCreated());
    }
    var first =
        AuthFlowSupport.json(
            mockMvc
                .perform(get(INVITATIONS).param("size", "2").cookie(ownerCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].email").value("c@example.com"))
                .andExpect(jsonPath("$.items[1].email").value("b@example.com"))
                .andReturn());
    mockMvc
        .perform(
            get(INVITATIONS)
                .param("size", "2")
                .param("before", first.get("nextBefore").asText())
                .cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].email").value("a@example.com"))
        .andExpect(jsonPath("$.nextBefore").doesNotExist());
    assertError(
        mockMvc.perform(get(INVITATIONS).param("size", "101").cookie(ownerCookie)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(get(INVITATIONS).param("before", "12").cookie(ownerCookie)),
        ErrorCode.INVALID_REQUEST);

    jdbcTemplate.update(
        "UPDATE office_membership_invitation SET requested_at = requested_at - interval '1 minute'");
    invite("a@example.com").andExpect(status().isCreated());
    list(ownerCookie)
        .andExpect(jsonPath("$.items[0].email").value("a@example.com"))
        .andExpect(jsonPath("$.items[1].email").value("c@example.com"))
        .andExpect(jsonPath("$.items[2].email").value("b@example.com"));
  }

  @Test
  void 기한이_지나고_30일이_넘은_초대_주소는_지운다() throws Exception {
    invite(UNKNOWN).andExpect(status().isCreated());
    invite("recent@example.com").andExpect(status().isCreated());
    jdbcTemplate.update(
        "UPDATE office_membership_invitation SET expires_at = now() - interval '31 days' WHERE"
            + " email = ?",
        UNKNOWN);

    assertThat(processor.purge()).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT email FROM office_membership_invitation", String.class))
        .containsExactly("recent@example.com");
  }

  @Test
  void 탈퇴하면_수락한_초대만_지우고_수락_전_초대는_목록에서_그대로_보인다() throws Exception {
    AppUser accepted = saveEmailUser("accepted@example.com", "010-7100-0004");
    invite(accepted.getEmail()).andExpect(status().isCreated());
    accept(accepted).andExpect(status().isOk());
    invite(free.getEmail()).andExpect(status().isCreated());

    withdrawalService.releaseForWithdrawal(accepted.getId(), Instant.now());
    withdrawalService.releaseForWithdrawal(free.getId(), Instant.now());

    list(ownerCookie)
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].email").value(free.getEmail()))
        .andExpect(jsonPath("$.items[0].status").value("SENT"));
  }

  @Test
  void 받은_사람이_거절해도_대표에게는_보낸_상태_그대로다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    mockMvc
        .perform(
            jsonPost(
                "/api/memberships/" + membershipOf(free) + "/cancel", "", kakaoSessionFor(free)))
        .andExpect(status().isOk());

    list(ownerCookie).andExpect(jsonPath("$.items[0].status").value("SENT"));
    runner.run(new Ref(invitationId(free.getEmail()), 1));
    assertThat(invitedMemberships(free)).isEqualTo(1);
    assertThat(mailsTo(free.getEmail())).isEqualTo(1);
  }

  @Test
  void 다시_초대한_것을_처리하기_전에_취소해도_앞선_초대까지_끝난다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    Ref renewed = reinviteWithoutProcessing(free.getEmail(), OfficeMembershipRole.AGENT);

    cancel(free.getEmail()).andExpect(status().isOk());

    assertThat(statusOf(free)).isEqualTo("CANCELLED");
    runner.run(renewed);
    assertThat(invitedMemberships(free)).isEqualTo(1);
    assertThat(mailsTo(free.getEmail())).isEqualTo(1);
    assertError(accept(free), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 기능을_켜기_전에_보낸_초대도_같은_주소로_다시_초대한_뒤_취소하면_끝난다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    jdbcTemplate.update("DELETE FROM office_membership_invitation");
    reinviteWithoutProcessing(free.getEmail(), OfficeMembershipRole.AGENT);

    cancel(free.getEmail()).andExpect(status().isOk());

    assertThat(statusOf(free)).isEqualTo("CANCELLED");
  }

  @Test
  void 앞_번호로_시작한_처리는_다시_초대한_뒤에는_버린다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    Ref old = new Ref(invitationId(free.getEmail()), 1);
    Ref renewed = reinviteWithoutProcessing(free.getEmail(), OfficeMembershipRole.AGENT);

    runner.run(old);
    processor.delivered(old);
    assertThat(mailsTo(free.getEmail())).isEqualTo(1);
    assertThat(processor.due()).containsExactly(renewed);

    runner.runDue();
    assertThat(mailsTo(free.getEmail())).isEqualTo(2);
    assertThat(processor.due()).isEmpty();
  }

  @Test
  void 수락한_뒤에_처리된_재초대는_역할을_바꾸지_않는다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    Ref renewed = reinviteWithoutProcessing(free.getEmail(), OfficeMembershipRole.DEPUTY);
    accept(free).andExpect(status().isOk());

    runner.run(renewed);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT role FROM office_membership WHERE user_id = ?", String.class, free.getId()))
        .isEqualTo("AGENT");
    assertThat(mailsTo(free.getEmail())).isEqualTo(1);
    list(ownerCookie).andExpect(jsonPath("$.items[0].status").value("ACCEPTED"));
  }

  @Test
  void 이미_함께_일하는_직원을_초대해도_수락으로_보이지_않는다() throws Exception {
    AppUser colleague = saveEmailUser("colleague@example.com", "010-7100-0005");
    data().approvedStaffIn(owner.office(), colleague, OfficeMembershipRole.AGENT);

    invite(colleague.getEmail()).andExpect(status().isCreated());

    list(ownerCookie).andExpect(jsonPath("$.items[0].status").value("SENT"));
    assertThat(mailsTo(colleague.getEmail())).isZero();
  }

  @Test
  void 소속_번호로_하는_예전_취소와_재발송은_수락_전에는_404이고_수락_뒤에는_409다() throws Exception {
    invite(free.getEmail()).andExpect(status().isCreated());
    long membership = membershipOf(free);
    for (String action : List.of("invitation/cancel", "invitation/resend", "approve")) {
      assertError(owned(membership, action, ""), ErrorCode.RESOURCE_NOT_FOUND);
    }
    for (String action : List.of("reject", "suspend")) {
      assertError(owned(membership, action, "{\"reason\":\"사유\"}"), ErrorCode.RESOURCE_NOT_FOUND);
    }
    accept(free).andExpect(status().isOk());
    for (String action : List.of("invitation/cancel", "invitation/resend")) {
      assertError(owned(membership, action, ""), ErrorCode.INVALID_TRANSITION);
    }
  }

  @Test
  void 발송에_실패한_뒤_시험_사무소로_분류되면_다시_보내지_않는다() throws Exception {
    failMail();
    invite(free.getEmail()).andExpect(status().isCreated());
    doReturn(true).when(internalTestOffices).isInternalTest(owner.office().getId());
    makeDue();
    reset(stubMail);

    runner.runDue();

    assertThat(mailsTo(free.getEmail())).isZero();
    assertThat(processor.due()).isEmpty();
  }

  @Test
  void 재시도는_같은_멱등_키로_보내고_끝내_실패하면_작업_실패로_남긴다() throws Exception {
    failMail();
    invite(free.getEmail()).andExpect(status().isCreated());
    for (int i = 0; i < MembershipInvitationRepository.MAX_ATTEMPTS; i++) {
      makeDue();
      runner.runDue();
    }
    makeDue();
    runner.runDue();

    var mails = ArgumentCaptor.forClass(MailMessage.class);
    verify(stubMail, times(MembershipInvitationRepository.MAX_ATTEMPTS)).send(mails.capture());
    assertThat(mails.getAllValues())
        .extracting(MailMessage::idempotencyKey)
        .containsOnly("office-invitation/" + invitationId(free.getEmail()) + "/1");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM system_job_run WHERE job_name = 'membership-invitation' AND"
                    + " status = 'FAILED'",
                Long.class))
        .isEqualTo(1);
    assertThat(invitedMemberships(free)).isEqualTo(1);
    list(ownerCookie).andExpect(jsonPath("$.items[0].status").value("SENT"));
  }

  @Test
  void 나갔는지_모르는_메일은_중복을_막을_수_있는_발송처일_때만_다시_보낸다() throws Exception {
    failMail(new MailDeliveryException(false, false, "synthetic"));
    invite(free.getEmail()).andExpect(status().isCreated());
    makeDue();
    runner.runDue();
    verify(stubMail, times(1)).send(any(MailMessage.class));
    assertThat(processor.due()).isEmpty();

    doReturn(true).when(stubMail).supportsIdempotency();
    AppUser another = saveEmailUser("later@example.com", "010-7100-0009");
    invite(another.getEmail()).andExpect(status().isCreated());
    makeDue();
    runner.runDue();
    verify(stubMail, times(3)).send(any(MailMessage.class));
  }

  private void failMail() {
    failMail(new MailDeliveryException(false, true, "synthetic"));
  }

  private void failMail(MailDeliveryException failure) {
    doThrow(failure).when(stubMail).send(any(MailMessage.class));
  }

  private void makeDue() {
    jdbcTemplate.update(
        "UPDATE office_membership_invitation SET next_attempt_at = now() - interval '1 second'");
  }

  private Ref reinviteWithoutProcessing(String email, OfficeMembershipRole role) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    return invitations.accept(
        owner.office().getId(),
        email,
        role,
        false,
        owner.membership().getId(),
        now,
        now.plus(7, ChronoUnit.DAYS));
  }

  private long membershipOf(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT max(id) FROM office_membership WHERE user_id = ?", Long.class, user.getId());
  }

  private String statusOf(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM office_membership WHERE id = ?", String.class, membershipOf(user));
  }

  private ResultActions accept(AppUser user) throws Exception {
    return mockMvc.perform(
        jsonPost(
            "/api/memberships/" + membershipOf(user) + "/accept-invitation",
            "{}",
            kakaoSessionFor(user)));
  }

  private ResultActions cancel(String email) throws Exception {
    return mockMvc.perform(
        jsonPost(INVITATIONS + "/" + invitationId(email) + "/cancel", "", ownerCookie));
  }

  private ResultActions owned(long membership, String action, String body) throws Exception {
    return mockMvc.perform(
        jsonPost("/api/memberships/" + membership + "/" + action, body, ownerCookie));
  }
}
