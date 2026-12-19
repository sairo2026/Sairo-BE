package com.sairo.be.domain.support.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.support.entity.EnterpriseQuote;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.support.enterprise-lead-intake-enabled=false")
class EnterpriseLeadClosedIntegrationTest extends DeskIntegrationTestBase {

  @Test
  void 운영_기본값에서_기존_견적은_조회하고_거절할_수_있으며_수락할_수_없다() throws Exception {
    String trackingKey = "synthetic-existing-tracking-key";
    long operatorId = insertOperator("기존 견적 시험");
    long leadId =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO enterprise_lead (company_name, contact_name, contact_phone, contact_email,
              branch_count, expected_seats, migration_needed, content, tracking_key_hash, status,
              assigned_operator_id, quote_amount, quote_expires_at)
            VALUES ('시험 업체', '시험 담당자', '010-0000-0000', 'office@example.invalid', 1, 1,
              false, '합성 견적 시험', ?, 'QUOTED', ?, 100000, now() + interval '1 day')
            RETURNING id
            """,
            Long.class,
            HmacSupport.sha256Hex(trackingKey),
            operatorId);
    long quoteId =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO enterprise_quote (lead_id, version_no, office_count, seat_count, amount,
              service_scope, tax_amount, delivery_due_at, payment_method, refund_terms,
              expires_at, issued_by_operator_id, customer_terms_copy_version)
            VALUES (?, 1, 1, 1, 100000, '서비스 범위', 9091, current_date + 30, '계좌이체',
              '계약 조건에 따름', now() + interval '1 day', ?, ?)
            RETURNING id
            """,
            Long.class,
            leadId,
            operatorId,
            EnterpriseQuote.CURRENT_TERMS_COPY_VERSION);
    String leadPath = "/api/enterprise-leads/" + leadId;
    String quotePath = leadPath + "/quotes/" + quoteId;
    mockMvc
        .perform(get("/api/enterprise-leads/notice"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.intakeOpen").value(false));
    assertError(
        mockMvc.perform(AuthFlowSupport.jsonPost("/api/enterprise-leads", "{}")),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(get(leadPath).header("X-Tracking-Key", trackingKey))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.status").value("QUOTED"))
        .andExpect(jsonPath("$.quoteAcceptanceOpen").value(false))
        .andExpect(jsonPath("$.quoteTermsHash").doesNotExist())
        .andExpect(jsonPath("$.quoteTerms").doesNotExist());

    assertError(
        mockMvc.perform(
            AuthFlowSupport.jsonPost(quotePath + "/accept", "{}")
                .header("X-Tracking-Key", trackingKey)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT accepted_at IS NULL AND rejected_at IS NULL"
                    + " AND billing_invoice_id IS NULL FROM enterprise_quote WHERE id = ?",
                Boolean.class,
                quoteId))
        .isTrue();
    assertThat(count("enterprise_lead_status_history")).isZero();
    assertThat(count("enterprise_quote_acceptance_evidence")).isZero();

    mockMvc
        .perform(
            AuthFlowSupport.jsonPost(quotePath + "/reject", "{}")
                .header("X-Tracking-Key", trackingKey))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REJECTED"));
  }
}
