package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog.LegalNotice;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

abstract class LegalNoticeIntegrationTestBase extends AuthIntegrationTestBase {

  protected static final String AGENT_BODY =
      "{\"role\":\"AGENT\",\"qualificationNumber\":\"서울-2020-0001\","
          + "\"employmentReportConfirmed\":true,\"trainingConfirmed\":true}";

  @Autowired protected OfficeRepository officeRepository;
  @Autowired protected OfficeMembershipRepository officeMembershipRepository;

  protected TestData.Staff owner;
  protected Cookie ownerCookie;
  protected Office office;
  private int userSequence;

  @BeforeEach
  void setUpOffice() {
    owner = testData().approvedStaff(OfficeMembershipRole.OWNER);
    office = owner.office();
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

  protected TestData testData() {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository);
  }

  protected AppUser plainUser() {
    userSequence++;
    return saveEmailUser(
        "notice" + userSequence + "@example.com", String.format("010-7100-%04d", userSequence));
  }

  protected Cookie cookieOf(AppUser user) {
    return sessions.cookie(
        sessions.createMemberSession(
            new StaffPrincipal(user.getId(), null, null, user.getName(), null),
            Instant.now(),
            Instant.now()));
  }

  protected ResultActions post(String url, String body, Cookie cookie) throws Exception {
    return mockMvc.perform(cookie == null ? jsonPost(url, body) : jsonPost(url, body, cookie));
  }

  protected static String confirmationJson(LegalNoticeRoute route) {
    LegalNotice notice = LegalNoticeCatalog.of(route);
    return confirmationJson(notice.itemCode(), notice.version(), notice.contentHash());
  }

  protected static String staleConfirmationJson(LegalNoticeRoute route) {
    LegalNotice notice = LegalNoticeCatalog.of(route);
    return confirmationJson(notice.itemCode(), notice.version(), "0".repeat(64));
  }

  private static String confirmationJson(String itemCode, String version, String hash) {
    return "{\"itemCode\":\""
        + itemCode
        + "\",\"version\":\""
        + version
        + "\",\"contentHash\":\""
        + hash
        + "\"}";
  }

  protected static String withConfirmation(String objectJson, String confirmationJson) {
    String trimmed = objectJson.strip();
    String head = trimmed.substring(0, trimmed.length() - 1);
    String separator = head.strip().endsWith("{") ? "" : ",";
    return head + separator + "\"legalNoticeConfirmation\":" + confirmationJson + "}";
  }

  protected static String standaloneJson(LegalNoticeRoute route, Long officeId) {
    LegalNotice notice = LegalNoticeCatalog.of(route);
    return "{\"routeCode\":\""
        + route.name()
        + "\",\"itemCode\":\""
        + notice.itemCode()
        + "\",\"version\":\""
        + notice.version()
        + "\",\"contentHash\":\""
        + notice.contentHash()
        + "\""
        + (officeId == null ? "" : ",\"officeId\":" + officeId)
        + "}";
  }

  protected long confirmationCount() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM legal_notice_confirmation", Long.class);
  }

  protected long confirmationCount(String routeCode) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM legal_notice_confirmation WHERE route_code = ?",
        Long.class,
        routeCode);
  }

  protected long pendingRequest(AppUser user, String role) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
            + " qualification_number, employment_report_confirmed, training_confirmed) VALUES"
            + " (?, ?, ?, 'PENDING', 'REQUEST', ?, true, true) RETURNING id",
        Long.class,
        office.getId(),
        user.getId(),
        role,
        role.equals("AGENT") ? "서울-1" : null);
  }

  protected long invitation(AppUser user) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
            + " invitation_expires_at) VALUES (?, ?, 'AGENT', 'PENDING', 'INVITE',"
            + " now() + interval '48 hours') RETURNING id",
        Long.class,
        office.getId(),
        user.getId());
  }
}
