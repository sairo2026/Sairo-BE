package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.SubprocessingConsentCopy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.service.OpsConsentService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
@TestPropertySource(properties = "sairo.privacy.subprocessing-consent.enabled=true")
class OpsConsentIntegrationTest extends OpsConsoleTestBase {
  private static final String OWNER_PATH = "/api/offices/current/subprocessing-consent";
  private static final String STATUS = "/api/ops/offices/{officeId}/subprocessing-consent";
  private static final String AUDITS =
      "SELECT count(*) FROM ops_audit_log WHERE action_type='SUBPROCESSING_STATUS_VIEWED' AND"
          + " target_type='OFFICE' AND target_id=?";

  @Autowired private OpsConsentService service;
  @MockitoSpyBean private OpsAuditLogRepository audit;

  private void publish(long id, String type, String version, String age) {
    jdbcTemplate.update(
        "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
            + " requires_consent, effective_at, published_at, created_by_operator_id,"
            + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, ?, 'PUBLISHED', ?,"
            + " '요약', true, now() + (?::text)::interval, now() - interval '1 day', ?, ?, ?)",
        type,
        version,
        type + " 본문",
        age,
        id,
        id,
        id);
  }

  @Test
  void checksRoleOfficeAndPolicyBeforeReturningStatus() throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    var ops = sessionOf(operator("지원", OperatorRole.SUPPORT));
    assertError(mockMvc.perform(get(STATUS, office)), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(
            get(STATUS, office).cookie(sessionOf(operator("경영", OperatorRole.EXEC_VIEW)))),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(get(STATUS, Long.MAX_VALUE).cookie(ops)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(get(STATUS, office).cookie(ops)),
        ErrorCode.SUBPROCESSING_STATUS_UNAVAILABLE);
    assertThat(count(AUDITS, office)).isZero();
  }

  @Test
  void revocationAppliesToTheNextReadAndDoesNotDiscloseOfficeExistence() throws Exception {
    var operator = operator("지원", OperatorRole.SUPPORT, OperatorRole.EXEC_VIEW);
    var session = sessionOf(operator);
    long office = staff(OfficeMembershipRole.OWNER).office().getId();
    publish(operator.id(), "PROCESSING_OUTSOURCING", "2.0", "-2 hours");
    publish(operator.id(), "SUBPROCESSORS", "2.1", "-2 hours");
    mockMvc
        .perform(get(STATUS, office).cookie(session))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", containsString("no-store")))
        .andExpect(jsonPath("$.required.state").value("NOT_CONSENTED"));

    jdbcTemplate.update(
        "DELETE FROM operator_role_assignment WHERE operator_account_id = ? AND role = 'SUPPORT'",
        operator.id());
    assertError(mockMvc.perform(get(STATUS, office).cookie(session)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(get(STATUS, Long.MAX_VALUE).cookie(session)), ErrorCode.FORBIDDEN);
    assertThat(count(AUDITS, office)).isOne();
  }

  @Test
  void aDisabledAccountCannotReadWithAPreviouslyAuthenticatedRole() {
    var operator = operator("심사", OperatorRole.REVIEW);
    var principal = operator.principal();
    long office = staff(OfficeMembershipRole.OWNER).office().getId();
    jdbcTemplate.update(
        "UPDATE operator_account SET status = 'DISABLED' WHERE id = ?", operator.id());

    assertThatThrownBy(() -> service.status(principal, office))
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    assertThat(count(AUDITS, office)).isZero();
  }

  @Test
  void anAuditFailureRollsBackTheReadWithoutReturningConsentData() throws Exception {
    var operator = operator("심사", OperatorRole.REVIEW);
    var session = sessionOf(operator);
    long office = staff(OfficeMembershipRole.OWNER).office().getId();
    publish(operator.id(), "PROCESSING_OUTSOURCING", "2.0", "-2 hours");
    publish(operator.id(), "SUBPROCESSORS", "2.1", "-2 hours");
    doAnswer(
            invocation -> {
              invocation.callRealMethod();
              throw new IllegalStateException("audit rollback");
            })
        .when(audit)
        .insert(
            eq(operator.id()),
            eq("SUBPROCESSING_STATUS_VIEWED"),
            eq("OFFICE"),
            eq(office),
            anyString(),
            any(Instant.class));

    assertError(
        mockMvc
            .perform(get(STATUS, office).cookie(session))
            .andExpect(jsonPath("$.required").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.optional").doesNotHaveJsonPath()),
        ErrorCode.INTERNAL_ERROR);
    assertThat(count(AUDITS, office)).isZero();
  }

  @Test
  void followsOwnerLedgerWithoutLeakingEvidenceOrCrossingOffices() throws Exception {
    var operator = operator("이전", OperatorRole.MIGRATION);
    var ops = sessionOf(operator);
    var owner = staff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long other = staff(OfficeMembershipRole.OWNER).office().getId();
    var member = memberSession(owner);
    publish(operator.id(), "PROCESSING_OUTSOURCING", "2.0", "-2 hours");
    publish(operator.id(), "SUBPROCESSORS", "2.1", "-2 hours");
    String body =
        """
        {"noticeVersion":"2.0","providerListVersion":"2.1","copyVersion":"%s","purposeCodes":["SERVICE_INFRA","CUSTOMER_EMAIL_VERIFICATION"]}
        """
            .formatted(SubprocessingConsentCopy.VERSION);
    post(OWNER_PATH, body, member).andExpect(status().isOk());
    mockMvc
        .perform(get(STATUS, office).cookie(ops))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", containsString("no-store")))
        .andExpect(jsonPath("$.optional.state").value("CONSENTED"))
        .andExpect(jsonPath("$.optional.lastWithdrawal").doesNotExist());
    post(
            OWNER_PATH + "/withdrawals",
            "{\"purposeCodes\":[\"CUSTOMER_EMAIL_VERIFICATION\"]}",
            member)
        .andExpect(status().isOk());

    var result =
        mockMvc
            .perform(get(STATUS, office).cookie(ops))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(jsonPath("$.officeId").value(office))
            .andExpect(jsonPath("$.currentNoticeVersion").value("2.0"))
            .andExpect(jsonPath("$.currentProviderListVersion").value("2.1"))
            .andExpect(jsonPath("$.required.state").value("CONSENTED"))
            .andExpect(jsonPath("$.required.lastConsent.recordedAt", containsString("+09:00")))
            .andExpect(jsonPath("$.required.lastWithdrawal").doesNotExist())
            .andExpect(jsonPath("$.optional.state").value("WITHDRAWN"))
            .andExpect(jsonPath("$.optional.lastConsent.noticeVersion").value("2.0"))
            .andExpect(jsonPath("$.optional.lastWithdrawal.providerListVersion").value("2.1"))
            .andReturn();
    assertThat(result.getResponse().getContentAsString())
        .doesNotContain("recordedBy", "sha256", "Sha256", "copyVersion", "\"id\"", "body");
    assertThat(count(AUDITS + " AND operator_account_id=?", office, operator.id())).isEqualTo(2);
    mockMvc
        .perform(get(STATUS, other).cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.required.state").value("NOT_CONSENTED"))
        .andExpect(jsonPath("$.optional.lastConsent").doesNotExist());
    publish(operator.id(), "SUBPROCESSORS", "2.2", "-1 hour");
    mockMvc
        .perform(get(STATUS, office).cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.currentProviderListVersion").value("2.2"))
        .andExpect(jsonPath("$.required.state").value("RECONSENT_REQUIRED"))
        .andExpect(jsonPath("$.required.lastConsent.providerListVersion").value("2.1"))
        .andExpect(jsonPath("$.optional.state").value("WITHDRAWN"));
    assertThat(
            count(
                "SELECT count(*) FROM office_subprocessing_consent_event WHERE office_id=?",
                office))
        .isEqualTo(3);

    post(OWNER_PATH, body.replace("2.1", "2.2"), member).andExpect(status().isOk());
    var renewed =
        mockMvc
            .perform(get(STATUS, office).cookie(ops))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(jsonPath("$.required.state").value("CONSENTED"))
            .andExpect(jsonPath("$.optional.state").value("CONSENTED"))
            .andExpect(jsonPath("$.optional.lastConsent.providerListVersion").value("2.2"))
            .andExpect(jsonPath("$.optional.lastWithdrawal.providerListVersion").value("2.1"))
            .andReturn();
    assertThat(renewed.getResponse().getContentAsString())
        .doesNotContain("recordedBy", "sha256", "Sha256", "copyVersion", "\"id\"", "body");
    assertThat(count(AUDITS + " AND operator_account_id=?", office, operator.id())).isEqualTo(4);
  }
}
