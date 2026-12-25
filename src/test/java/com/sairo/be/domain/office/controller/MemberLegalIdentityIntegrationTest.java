package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPatch;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.AuthFlowSupport.withCsrf;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class MemberLegalIdentityIntegrationTest extends AuthIntegrationTestBase {

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  private TestData.Staff owner;
  private Cookie ownerCookie;
  private Office office;
  private int userSequence;

  @BeforeEach
  void setUp() {
    owner = data().approvedStaff(OfficeMembershipRole.OWNER);
    office = owner.office();
    ownerCookie = cookieOf(owner);
  }

  private TestData data() {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository);
  }

  private Cookie cookieOf(TestData.Staff staff) {
    return sessions.cookie(
        sessions.createMemberSession(staff.principal(), Instant.now(), Instant.now()));
  }

  private TestData.Staff staffIn(OfficeMembershipRole role) {
    return data()
        .approvedStaffIn(
            office, appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()), role);
  }

  private AppUser plainUser() {
    userSequence++;
    return saveEmailUser(
        "legal" + userSequence + "@example.com", String.format("010-7100-%04d", userSequence));
  }

  private long pending(String role) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
            + " qualification_number, employment_report_confirmed, training_confirmed) VALUES"
            + " (?, ?, ?, 'PENDING', 'REQUEST', ?, true, true) RETURNING id",
        Long.class,
        office.getId(),
        plainUser().getId(),
        role,
        role.equals("AGENT") ? "서울-1" : null);
  }

  private ResultActions approve(long id, String body) throws Exception {
    return mockMvc.perform(jsonPost("/api/memberships/" + id + "/approve", body, ownerCookie));
  }

  private ResultActions putLegalIdentity(
      long officeId, long membershipId, String body, Long version, Cookie cookie) throws Exception {
    var builder =
        put("/api/offices/" + officeId + "/memberships/" + membershipId + "/legal-identity")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body);
    if (version != null) {
      builder.header("If-Match", String.valueOf(version));
    }
    if (cookie != null) {
      builder.cookie(cookie);
    }
    return mockMvc.perform(withCsrf(builder));
  }

  private ResultActions record(long membershipId, String identity) throws Exception {
    return putLegalIdentity(
        office.getId(),
        membershipId,
        "{\"legalIdentity\":\"" + identity + "\",\"ownerConfirmed\":true}",
        versionOf(membershipId),
        ownerCookie);
  }

  private long versionOf(long id) {
    return jdbcTemplate.queryForObject(
        "SELECT version FROM office_membership WHERE id = ?", Long.class, id);
  }

  private Map<String, Object> rowOf(long id) {
    return jdbcTemplate.queryForMap(
        "SELECT role, status, legal_identity, legal_identity_confirmed_by_membership_id,"
            + " legal_identity_confirmed_at FROM office_membership WHERE id = ?",
        id);
  }

  @Test
  void 승인_본문의_NOT_ASSISTANT는_직원_그대로_승인하고_확인한_대표와_시각을_기록한다() throws Exception {
    long id = pending("AGENT");

    approve(id, "{\"legalStatus\":\"NOT_ASSISTANT\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"))
        .andExpect(jsonPath("$.status").value("APPROVED"));

    Map<String, Object> row = rowOf(id);
    assertThat(row.get("role")).isEqualTo("AGENT");
    assertThat(row.get("legal_identity")).isEqualTo("NOT_ASSISTANT");
    assertThat(row.get("legal_identity_confirmed_by_membership_id"))
        .isEqualTo(owner.membership().getId());
    assertThat(row.get("legal_identity_confirmed_at")).isNotNull();
  }

  @Test
  void 승인_본문의_UNCONFIRMED는_승인하되_확인_필요로_남는다() throws Exception {
    long id = pending("AGENT");

    approve(id, "{\"legalStatus\":\"UNCONFIRMED\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"));

    assertThat(rowOf(id).get("legal_identity")).isEqualTo("UNCONFIRMED");
    mockMvc
        .perform(get("/api/memberships/" + id).cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.legalIdentity").value("UNCONFIRMED"))
        .andExpect(jsonPath("$.legalIdentityNeedsConfirmation").value(true))
        .andExpect(jsonPath("$.legalIdentityConfirmedAt").exists());
  }

  @Test
  void 승인_본문의_ASSISTANT는_기존대로_중개보조원으로_지정하고_신분도_기록한다() throws Exception {
    long id = pending("AGENT");

    approve(id, "{\"legalStatus\":\"ASSISTANT\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("DEPUTY"));

    Map<String, Object> row = rowOf(id);
    assertThat(row.get("role")).isEqualTo("DEPUTY");
    assertThat(row.get("legal_identity")).isEqualTo("ASSISTANT");
    assertThat(row.get("legal_identity_confirmed_by_membership_id"))
        .isEqualTo(owner.membership().getId());
  }

  @Test
  void 중개보조원_한도를_넘는_ASSISTANT_승인은_409이고_역할과_신분을_바꾸지_않는다() throws Exception {
    for (int i = 0; i < 5; i++) {
      staffIn(OfficeMembershipRole.DEPUTY);
    }
    long id = pending("AGENT");

    assertError(approve(id, "{\"legalStatus\":\"ASSISTANT\"}"), ErrorCode.DEPUTY_QUOTA_EXCEEDED);

    Map<String, Object> row = rowOf(id);
    assertThat(row.get("role")).isEqualTo("AGENT");
    assertThat(row.get("status")).isEqualTo("PENDING");
    assertThat(row.get("legal_identity")).isNull();
  }

  @Test
  void 승인_본문을_생략하면_일반_직원으로_승인하고_법적_신분은_미기록이다() throws Exception {
    long withoutBody = pending("AGENT");
    long emptyBody = pending("AGENT");

    approve(withoutBody, "").andExpect(status().isOk());
    approve(emptyBody, "{}").andExpect(status().isOk());

    for (long id : List.of(withoutBody, emptyBody)) {
      Map<String, Object> row = rowOf(id);
      assertThat(row.get("role")).isEqualTo("AGENT");
      assertThat(row.get("legal_identity")).isNull();
      assertThat(row.get("legal_identity_confirmed_by_membership_id")).isNull();
      assertThat(row.get("legal_identity_confirmed_at")).isNull();
    }
  }

  @Test
  void 이미_중개보조원으로_접수된_요청에_NOT_ASSISTANT를_보내면_409이고_대기로_남는다() throws Exception {
    long id = pending("DEPUTY");

    assertError(
        approve(id, "{\"legalStatus\":\"NOT_ASSISTANT\"}"), ErrorCode.LEGAL_IDENTITY_ROLE_MISMATCH);

    Map<String, Object> row = rowOf(id);
    assertThat(row.get("status")).isEqualTo("PENDING");
    assertThat(row.get("role")).isEqualTo("DEPUTY");
    assertThat(row.get("legal_identity")).isNull();
    approve(id, "{\"legalStatus\":\"UNCONFIRMED\"}").andExpect(status().isOk());
    assertThat(rowOf(id).get("legal_identity")).isEqualTo("UNCONFIRMED");
  }

  @Test
  void 승인_본문의_허용되지_않은_신분_값은_400이고_대기로_남는다() throws Exception {
    long id = pending("AGENT");

    for (String invalid : List.of("DEPUTY", "assistant", "AGENT", "")) {
      assertError(approve(id, "{\"legalStatus\":\"" + invalid + "\"}"), ErrorCode.INVALID_REQUEST);
    }
    assertThat(rowOf(id).get("status")).isEqualTo("PENDING");
  }

  @Test
  void 신분_기록은_대표만_쓰고_결과와_이력을_남긴다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    long before = versionOf(id);

    record(id, "NOT_ASSISTANT")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.membershipId").value(id))
        .andExpect(jsonPath("$.officeId").value(office.getId()))
        .andExpect(jsonPath("$.role").value("AGENT"))
        .andExpect(jsonPath("$.legalIdentity").value("NOT_ASSISTANT"))
        .andExpect(jsonPath("$.legalIdentityConfirmedAt").exists())
        .andExpect(jsonPath("$.legalIdentityNeedsConfirmation").value(false))
        .andExpect(jsonPath("$.version").value(before + 1));

    Map<String, Object> row = rowOf(id);
    assertThat(row.get("legal_identity_confirmed_by_membership_id"))
        .isEqualTo(owner.membership().getId());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE membership_id = ?"
                    + " AND reason = 'LEGAL_IDENTITY_RECORDED: NOT_ASSISTANT'"
                    + " AND changed_by_membership_id = ? AND changed_by_type = 'OWNER'",
                Long.class,
                id,
                owner.membership().getId()))
        .isEqualTo(1L);

    record(id, "UNCONFIRMED")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.legalIdentityNeedsConfirmation").value(true));
  }

  @Test
  void 중개보조원_기록은_DEPUTY_역할일_때만_중개보조원_아님은_AGENT_역할일_때만_된다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    var deputy = staffIn(OfficeMembershipRole.DEPUTY);

    assertError(
        record(agent.membership().getId(), "ASSISTANT"), ErrorCode.LEGAL_IDENTITY_ROLE_MISMATCH);
    assertError(
        record(deputy.membership().getId(), "NOT_ASSISTANT"),
        ErrorCode.LEGAL_IDENTITY_ROLE_MISMATCH);
    assertThat(rowOf(agent.membership().getId()).get("legal_identity")).isNull();
    assertThat(rowOf(deputy.membership().getId()).get("legal_identity")).isNull();

    record(deputy.membership().getId(), "ASSISTANT")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.legalIdentity").value("ASSISTANT"))
        .andExpect(jsonPath("$.legalIdentityNeedsConfirmation").value(false));
    record(deputy.membership().getId(), "UNCONFIRMED").andExpect(status().isOk());
    record(agent.membership().getId(), "UNCONFIRMED").andExpect(status().isOk());
  }

  @Test
  void 대표_본인_행과_대표_확인_누락과_버전_누락은_거절한다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    long ownerId = owner.membership().getId();

    assertError(record(ownerId, "UNCONFIRMED"), ErrorCode.INVALID_REQUEST);
    assertError(
        putLegalIdentity(
            office.getId(),
            id,
            "{\"legalIdentity\":\"NOT_ASSISTANT\",\"ownerConfirmed\":false}",
            versionOf(id),
            ownerCookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        putLegalIdentity(
            office.getId(),
            id,
            "{\"legalIdentity\":\"NOT_ASSISTANT\"}",
            versionOf(id),
            ownerCookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        putLegalIdentity(
            office.getId(),
            id,
            "{\"legalIdentity\":\"MAYBE\",\"ownerConfirmed\":true}",
            versionOf(id),
            ownerCookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        putLegalIdentity(
            office.getId(),
            id,
            "{\"legalIdentity\":\"NOT_ASSISTANT\",\"ownerConfirmed\":true}",
            null,
            ownerCookie),
        ErrorCode.INVALID_REQUEST);
    assertError(
        putLegalIdentity(
            office.getId(),
            id,
            "{\"legalIdentity\":\"NOT_ASSISTANT\",\"ownerConfirmed\":true}",
            versionOf(id) + 5,
            ownerCookie),
        ErrorCode.VERSION_CONFLICT);
    assertThat(rowOf(id).get("legal_identity")).isNull();
    assertThat(rowOf(ownerId).get("legal_identity")).isNull();
  }

  @Test
  void 승인되지_않은_구성원에게는_기록하지_않는다() throws Exception {
    long id = pending("AGENT");

    assertError(record(id, "NOT_ASSISTANT"), ErrorCode.INVALID_TRANSITION);
    assertThat(rowOf(id).get("legal_identity")).isNull();
  }

  @Test
  void 직원과_비로그인은_신분을_기록할_수_없다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    String body = "{\"legalIdentity\":\"NOT_ASSISTANT\",\"ownerConfirmed\":true}";

    assertError(
        putLegalIdentity(office.getId(), id, body, versionOf(id), cookieOf(agent)),
        ErrorCode.FORBIDDEN);
    assertError(
        putLegalIdentity(office.getId(), id, body, versionOf(id), null), ErrorCode.UNAUTHENTICATED);
    assertThat(rowOf(id).get("legal_identity")).isNull();
  }

  @Test
  void 다른_사무소_구성원이나_사무소_경로가_어긋나면_404이고_값은_그대로다() throws Exception {
    var agent = staffIn(OfficeMembershipRole.AGENT);
    long id = agent.membership().getId();
    var otherOwner = data().approvedStaff(OfficeMembershipRole.OWNER);
    Cookie otherCookie = cookieOf(otherOwner);
    String body = "{\"legalIdentity\":\"NOT_ASSISTANT\",\"ownerConfirmed\":true}";

    assertError(
        putLegalIdentity(otherOwner.office().getId(), id, body, versionOf(id), otherCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        putLegalIdentity(office.getId(), id, body, versionOf(id), otherCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        putLegalIdentity(otherOwner.office().getId(), id, body, versionOf(id), ownerCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        putLegalIdentity(office.getId(), 99999L, body, 1L, ownerCookie),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(rowOf(id).get("legal_identity")).isNull();
  }

  @Test
  void 목록과_상세는_대표에게만_신분과_확인_필요_값을_준다() throws Exception {
    var unrecorded = staffIn(OfficeMembershipRole.AGENT);
    var deputy = staffIn(OfficeMembershipRole.DEPUTY);
    var assistant = staffIn(OfficeMembershipRole.DEPUTY);
    jdbcTemplate.update(
        "UPDATE office_membership SET legal_identity = 'ASSISTANT',"
            + " legal_identity_confirmed_by_membership_id = ?, legal_identity_confirmed_at = now()"
            + " WHERE id = ?",
        owner.membership().getId(),
        assistant.membership().getId());

    var listed =
        mockMvc
            .perform(get("/api/offices/current/memberships").cookie(ownerCookie))
            .andExpect(status().isOk())
            .andReturn();
    Map<Long, Object[]> byId = new java.util.HashMap<>();
    for (var item : AuthFlowSupport.json(listed).get("items")) {
      byId.put(
          item.get("membershipId").asLong(),
          new Object[] {
            item.get("legalIdentity").isNull() ? null : item.get("legalIdentity").asString(),
            item.get("legalIdentityNeedsConfirmation").asBoolean()
          });
    }
    assertThat(byId.get(owner.membership().getId())[1]).isEqualTo(false);
    assertThat(byId.get(unrecorded.membership().getId())).containsExactly(null, true);
    assertThat(byId.get(deputy.membership().getId())).containsExactly(null, true);
    assertThat(byId.get(assistant.membership().getId())).containsExactly("ASSISTANT", false);

    var staffView =
        mockMvc
            .perform(get("/api/offices/current/memberships").cookie(cookieOf(unrecorded)))
            .andExpect(status().isOk())
            .andReturn();
    boolean assistantRowFound = false;
    for (var item : AuthFlowSupport.json(staffView).get("items")) {
      assertThat(item.get("legalIdentity") == null || item.get("legalIdentity").isNull()).isTrue();
      assertThat(
              item.get("legalIdentityConfirmedAt") == null
                  || item.get("legalIdentityConfirmedAt").isNull())
          .isTrue();
      assertThat(
              item.get("legalIdentityNeedsConfirmation") == null
                  || item.get("legalIdentityNeedsConfirmation").isNull())
          .isTrue();
      assistantRowFound |= item.get("membershipId").asLong() == assistant.membership().getId();
    }
    assertThat(assistantRowFound).isTrue();
    assertThat(staffView.getResponse().getContentAsString())
        .doesNotContain("\"ASSISTANT\"", "NOT_ASSISTANT", "UNCONFIRMED");
    mockMvc
        .perform(get("/api/memberships/" + deputy.membership().getId()).cookie(ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.legalIdentity").doesNotExist())
        .andExpect(jsonPath("$.legalIdentityNeedsConfirmation").value(true));
  }

  @Test
  void 역할이_실제로_바뀌면_기록된_신분은_비워지고_바뀌지_않으면_남는다() throws Exception {
    var deputy = staffIn(OfficeMembershipRole.DEPUTY);
    long id = deputy.membership().getId();
    record(id, "ASSISTANT").andExpect(status().isOk());
    grantStepUp(ownerCookie);

    mockMvc
        .perform(
            jsonPatch("/api/memberships/" + id + "/role", "{\"role\":\"DEPUTY\"}", ownerCookie)
                .header("If-Match", String.valueOf(versionOf(id))))
        .andExpect(status().isOk());
    assertThat(rowOf(id).get("legal_identity")).isEqualTo("ASSISTANT");
    grantStepUp(ownerCookie);

    mockMvc
        .perform(
            jsonPatch(
                    "/api/memberships/" + id + "/role",
                    "{\"role\":\"AGENT\",\"qualificationNumber\":\"서울-2020-0002\","
                        + "\"ownerConfirmed\":true}",
                    ownerCookie)
                .header("If-Match", String.valueOf(versionOf(id))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("AGENT"));
    Map<String, Object> row = rowOf(id);
    assertThat(row.get("legal_identity")).isNull();
    assertThat(row.get("legal_identity_confirmed_by_membership_id")).isNull();
    assertThat(row.get("legal_identity_confirmed_at")).isNull();
  }
}
