package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.home.service.NotificationDeliveryService;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(properties = "sairo.membership.result-notice.enabled=true")
class MembershipNotificationIntegrationTest extends AuthIntegrationTestBase {

  private static final String AGENT_BODY =
      "{\"role\":\"AGENT\",\"qualificationNumber\":\"서울-2020-0001\","
          + "\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}";
  private static final String DEPUTY_BODY =
      "{\"role\":\"DEPUTY\",\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}";

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private NotificationDeliveryService deliveryService;

  private TestData.Staff owner;
  private TestData.Staff otherOwner;
  private Cookie ownerCookie;
  private Office office;
  private int userSequence;

  @BeforeEach
  void setUp() {
    TestData data = new TestData(appUserRepository, officeRepository, officeMembershipRepository);
    owner = data.approvedStaff(OfficeMembershipRole.OWNER);
    office = owner.office();
    otherOwner = data.approvedStaff(OfficeMembershipRole.OWNER);
    ownerCookie =
        sessions.cookie(
            sessions.createMemberSession(owner.principal(), Instant.now(), Instant.now()));
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address, applicant_registration_relation,"
            + " resulting_office_id, reviewed_at) SELECT ?, 'APPROVED', entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " name, representative_name, representative_phone, address, '대표', id, now()"
            + " FROM office WHERE id = ?",
        owner.user().getId(),
        office.getId());
  }

  private AppUser plainUser() {
    userSequence++;
    return saveEmailUser(
        "member" + userSequence + "@example.com", String.format("010-7100-%04d", userSequence));
  }

  private Cookie cookieOf(AppUser user) {
    return sessions.cookie(
        sessions.createMemberSession(
            new StaffPrincipal(user.getId(), null, null, user.getName(), null),
            Instant.now(),
            Instant.now()));
  }

  private ResultActions post(String url, String body, Cookie cookie) throws Exception {
    return mockMvc.perform(jsonPost(url, body, cookie));
  }

  private long pendingMembershipOf(Long userId) {
    return jdbcTemplate.queryForObject(
        "SELECT id FROM office_membership WHERE user_id = ? AND status = 'PENDING'",
        Long.class,
        userId);
  }

  private List<Map<String, Object>> notificationsOf(String type) {
    return jdbcTemplate.queryForList(
        "SELECT id, recipient_user_id, office_id, message, target_type, target_id FROM"
            + " notification WHERE notification_type = ? ORDER BY recipient_user_id, id",
        type);
  }

  private long recipientOf(Map<String, Object> row) {
    return ((Number) row.get("recipient_user_id")).longValue();
  }

  private long targetOf(Map<String, Object> row) {
    return ((Number) row.get("target_id")).longValue();
  }

  private long pendingEmailDeliveries(Map<String, Object> row) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification_delivery WHERE notification_id = ? AND channel ="
            + " 'EMAIL' AND status = 'PENDING'",
        Long.class,
        ((Number) row.get("id")).longValue());
  }

  @Test
  void 참여_요청은_해당_사무소_대표에게만_알림과_이메일_전달_대기를_만들고_신청자와_다른_사무소에는_만들지_않는다() throws Exception {
    AppUser applicant = plainUser();
    post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookieOf(applicant))
        .andExpect(status().isCreated());
    long membershipId = pendingMembershipOf(applicant.getId());

    List<Map<String, Object>> rows = notificationsOf("MEMBERSHIP_APPROVAL_NEEDED");
    assertThat(rows).extracting(this::recipientOf).containsExactly(owner.user().getId());
    for (Map<String, Object> row : rows) {
      assertThat(((Number) row.get("office_id")).longValue()).isEqualTo(office.getId());
      assertThat(row.get("target_type")).isEqualTo("MEMBERSHIP");
      assertThat(targetOf(row)).isEqualTo(membershipId);
      assertThat((String) row.get("message"))
          .contains(applicant.getName())
          .contains("직원")
          .doesNotContain("서울-2020-0001")
          .doesNotContain(applicant.getPhone())
          .doesNotContain(applicant.getEmail());
      assertThat(pendingEmailDeliveries(row)).isEqualTo(1L);
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE recipient_user_id IN (?, ?)",
                Long.class,
                applicant.getId(),
                otherOwner.user().getId()))
        .isZero();
  }

  @Test
  void 진행_중인_요청이_있어_409면_알림이_늘지_않는다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    String url = "/api/offices/" + office.getId() + "/memberships";
    post(url, AGENT_BODY, cookie).andExpect(status().isCreated());
    post(url, AGENT_BODY, cookie).andExpect(status().isConflict());
    assertThat(notificationsOf("MEMBERSHIP_APPROVAL_NEEDED")).hasSize(1);
  }

  private long requestedMembership(AppUser applicant) throws Exception {
    post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookieOf(applicant))
        .andExpect(status().isCreated());
    return pendingMembershipOf(applicant.getId());
  }

  private String deliveryStatusOf(Map<String, Object> row) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM notification_delivery WHERE notification_id = ? AND channel = 'EMAIL'",
        String.class,
        ((Number) row.get("id")).longValue());
  }

  @Test
  void 참여_승인은_신청자에게_알림과_메일을_한_번만_보내고_다시_눌러도_늘지_않는다() throws Exception {
    AppUser applicant = plainUser();
    long membershipId = requestedMembership(applicant);
    post("/api/memberships/" + membershipId + "/approve", "", ownerCookie)
        .andExpect(status().isOk());
    post("/api/memberships/" + membershipId + "/approve", "", ownerCookie)
        .andExpect(status().isConflict());

    List<Map<String, Object>> rows = notificationsOf("MEMBERSHIP_RESULT");
    assertThat(rows).extracting(this::recipientOf).containsExactly(applicant.getId());
    Map<String, Object> row = rows.getFirst();
    assertThat(row)
        .containsEntry("office_id", null)
        .containsEntry("target_type", "NONE")
        .containsEntry("target_id", null);
    assertThat((String) row.get("message")).contains(office.getName()).contains("승인");
    assertThat(pendingEmailDeliveries(row)).isEqualTo(1L);

    deliveryService.deliverDue();
    deliveryService.deliverDue();
    assertThat(deliveryStatusOf(row)).isEqualTo("DELIVERED");
    assertThat(mailSender.sent())
        .filteredOn(mail -> mail.to().equals(applicant.getEmail()))
        .hasSize(1);
  }

  @Test
  void 참여_거절은_소속이_없는_신청자의_알림함과_메일에_남고_사유는_문구에_넣지_않는다() throws Exception {
    AppUser applicant = plainUser();
    long membershipId = requestedMembership(applicant);
    String url = "/api/memberships/" + membershipId + "/reject";
    post(url, "{\"reason\":\"재직을 확인할 수 없습니다\"}", ownerCookie).andExpect(status().isOk());
    post(url, "{\"reason\":\"다시 누름\"}", ownerCookie).andExpect(status().isConflict());

    List<Map<String, Object>> rows = notificationsOf("MEMBERSHIP_RESULT");
    assertThat(rows).extracting(this::recipientOf).containsExactly(applicant.getId());
    Map<String, Object> row = rows.getFirst();
    assertThat(row).containsEntry("office_id", null).containsEntry("target_type", "NONE");
    assertThat((String) row.get("message"))
        .contains(office.getName())
        .contains("거절")
        .doesNotContain("재직을 확인할 수 없습니다");
    Cookie applicantCookie = cookieOf(applicant);
    mockMvc
        .perform(get("/api/notifications").cookie(applicantCookie))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(get("/api/me/notifications").cookie(applicantCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].type").value("MEMBERSHIP_RESULT"))
        .andExpect(jsonPath("$.items[0].read").value(false));
    long notificationId = ((Number) row.get("id")).longValue();
    post("/api/me/notifications/" + notificationId + "/read", "", ownerCookie)
        .andExpect(status().isNotFound());
    post("/api/me/notifications/" + notificationId + "/read", "", applicantCookie)
        .andExpect(status().isNoContent());
    mockMvc
        .perform(get("/api/me/notifications").param("unreadOnly", "true").cookie(applicantCookie))
        .andExpect(jsonPath("$.items.length()").value(0));
    mockMvc
        .perform(get("/api/me/notifications").cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));

    deliveryService.deliverDue();
    assertThat(deliveryStatusOf(row)).isEqualTo("DELIVERED");
  }

  @Test
  void 결과_알림_저장이_실패해도_승인과_거절_결정과_이력은_남는다() throws Exception {
    long approved = requestedMembership(plainUser());
    long rejected = requestedMembership(plainUser());
    jdbcTemplate.execute(
        "CREATE FUNCTION fail_result_notice() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE"
            + " EXCEPTION 'synthetic'; END $$");
    jdbcTemplate.execute(
        "CREATE TRIGGER fail_result_notice BEFORE INSERT ON notification_delivery FOR EACH ROW"
            + " EXECUTE FUNCTION fail_result_notice()");
    try {
      post("/api/memberships/" + approved + "/approve", "", ownerCookie).andExpect(status().isOk());
      post("/api/memberships/" + rejected + "/reject", "{\"reason\":\"사유\"}", ownerCookie)
          .andExpect(status().isOk());
    } finally {
      jdbcTemplate.execute("DROP TRIGGER fail_result_notice ON notification_delivery");
      jdbcTemplate.execute("DROP FUNCTION fail_result_notice()");
    }
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT m.status || '/' || h.to_status FROM office_membership m JOIN"
                    + " office_membership_status_history h ON h.membership_id = m.id AND h.from_status ="
                    + " 'PENDING' WHERE m.id IN (?, ?) ORDER BY m.id",
                String.class,
                approved,
                rejected))
        .containsExactly("APPROVED/APPROVED", "REJECTED/REJECTED");
    assertThat(notificationsOf("MEMBERSHIP_RESULT")).isEmpty();
  }

  @Test
  void 거절_뒤_재신청도_대표에게_새_알림을_만든다() throws Exception {
    AppUser applicant = plainUser();
    Cookie cookie = cookieOf(applicant);
    post("/api/offices/" + office.getId() + "/memberships", AGENT_BODY, cookie)
        .andExpect(status().isCreated());
    long first = pendingMembershipOf(applicant.getId());
    post("/api/memberships/" + first + "/reject", "{\"reason\":\"사유\"}", ownerCookie)
        .andExpect(status().isOk());
    post("/api/memberships/" + first + "/reapplication-start", DEPUTY_BODY, cookie)
        .andExpect(status().isOk());
    long second = pendingMembershipOf(applicant.getId());

    List<Map<String, Object>> rows = notificationsOf("MEMBERSHIP_APPROVAL_NEEDED");
    assertThat(rows).hasSize(2);
    assertThat(
            rows.stream()
                .filter(row -> targetOf(row) == second)
                .map(row -> (String) row.get("message")))
        .hasSize(1)
        .allMatch(message -> message.contains("직원"));
  }

  @Test
  void 초대는_초대받은_사람에게만_알리고_수락하면_대표에게_승인_요청을_알린다() throws Exception {
    AppUser invitee = plainUser();
    post(
            "/api/offices/current/memberships/invite",
            "{\"email\":\"" + invitee.getEmail() + "\",\"role\":\"AGENT\"}",
            ownerCookie)
        .andExpect(status().isCreated());
    long membershipId = pendingMembershipOf(invitee.getId());

    List<Map<String, Object>> invitations = notificationsOf("INVITATION");
    assertThat(invitations).hasSize(1);
    Map<String, Object> invitation = invitations.get(0);
    assertThat(recipientOf(invitation)).isEqualTo(invitee.getId());
    assertThat(invitation.get("target_type")).isEqualTo("MEMBERSHIP");
    assertThat(targetOf(invitation)).isEqualTo(membershipId);
    assertThat((String) invitation.get("message")).contains(office.getName());
    assertThat(pendingEmailDeliveries(invitation)).isZero();
    assertThat(notificationsOf("MEMBERSHIP_APPROVAL_NEEDED")).isEmpty();

    post("/api/memberships/" + membershipId + "/accept-invitation", AGENT_BODY, cookieOf(invitee))
        .andExpect(status().isOk());
    assertThat(notificationsOf("MEMBERSHIP_APPROVAL_NEEDED"))
        .extracting(this::recipientOf)
        .containsExactly(owner.user().getId());
    assertThat(notificationsOf("INVITATION")).hasSize(1);
  }
}
