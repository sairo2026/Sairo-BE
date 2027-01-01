package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractExpiryNoticeService;
import com.sairo.be.domain.contract.service.ContractFollowupService;
import com.sairo.be.domain.contract.service.ContractScheduleNoticeService;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.contract.notice-timing-enabled=true",
      "sairo.contract.followup-extended-enabled=true",
      "sairo.contract.followup-extended-from=2020-01-01"
    })
class ContractScheduleRuntimeRoleIntegrationTest extends ContractRuntimeRoleTestBase {

  private static final Path VERIFY = DEPLOYED.resolve("verify-v150.sql");

  @Autowired private ContractFollowupService followupService;
  @Autowired private ContractExpiryNoticeService expiryNotices;
  @Autowired private ContractScheduleNoticeService scheduleNotices;

  @Test
  void 검증_SQL은_권한이_정한_것과_다르면_통과하지_않는다() throws Exception {
    assertThat(verified(VERIFY)).isTrue();

    admin("REVOKE UPDATE ON public.contract_notice_timing FROM " + MEMBER);
    assertThat(verified(VERIFY)).isFalse();
    admin("GRANT UPDATE ON public.contract_notice_timing TO " + MEMBER);
    assertThat(verified(VERIFY)).isTrue();

    admin("GRANT INSERT ON public.contract_notice_timing TO " + OPERATOR);
    assertThat(verified(VERIFY)).isFalse();
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '"',
      value = {
        "contract_notice_timing|PRIMARY KEY (office_id, notice_kind)"
            + "|PRIMARY KEY (notice_kind, office_id)",
        "contract_notice_timing|REFERENCES office(id) ON DELETE CASCADE|REFERENCES office(id)",
        "contract_notice_timing|REFERENCES office_membership(id, office_id)"
            + "|REFERENCES office_membership(id, office_id) ON DELETE CASCADE",
        "contract_notice_timing|'MOVE_IN'::character varying"
            + "|'MOVE_IN'::character varying, 'OTHER'::character varying",
        "contract_notice_timing|<> 'LEASE_EXPIRY'|<> 'INTERIM'",
        "contract_notice_timing|<= 6|<= 7",
        "contract_notice_timing|90 >=|91 >=",
        "task|'MANUAL'::character varying, 'VISIT'|'VISIT'",
        "task|source_id IS NOT NULL|source_id IS NULL",
        "contract_status_history|= 'AUTO'|= 'MANUAL'"
      })
  void 검증_SQL은_제약_정의가_하나라도_다르면_통과하지_않는다(String table, String part, String changed)
      throws Exception {
    assertRejectsConstraint(VERIFY, table, part, changed);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ALTER TABLE public.contract_notice_timing ALTER COLUMN changed_at SET DEFAULT now()",
        "ALTER TABLE public.task ALTER COLUMN auto_completed_at SET DEFAULT now()",
        "ALTER TABLE public.contract_notice_timing ADD CONSTRAINT extra_check CHECK"
            + " (office_id > 0)",
        "ALTER TABLE public.task ADD CONSTRAINT extra_check CHECK (source_type <>"
            + " 'CONTRACT_MATURITY') NOT VALID",
        "ALTER TABLE public.task ADD CONSTRAINT extra_check CHECK (auto_completed_at"
            + " IS NULL) NOT VALID",
        "ALTER TABLE public.contract_status_history ADD CONSTRAINT extra_check CHECK"
            + " (change_origin IS NULL) NOT VALID",
        "ALTER TABLE public.task DROP CONSTRAINT task_check, ADD CONSTRAINT task_check CHECK"
            + " ((source_type <> 'MANUAL') = (source_id IS NOT NULL)) NOT VALID",
        "GRANT SELECT (lead_days) ON public.contract_notice_timing TO PUBLIC",
        "GRANT SELECT ON public.task TO PUBLIC",
        "GRANT INSERT ON public.contract_status_history TO PUBLIC",
        "GRANT SELECT (auto_completed_at) ON public.task TO PUBLIC",
        "GRANT UPDATE (change_origin) ON public.contract_status_history TO PUBLIC",
        "REVOKE INSERT ON public.task FROM sairo_member_runtime",
        "REVOKE INSERT ON public.task FROM sairo_operator_runtime",
        "REVOKE UPDATE ON public.task FROM sairo_operator_runtime",
        "REVOKE INSERT ON public.contract_status_history FROM sairo_member_runtime",
        "REVOKE INSERT ON public.contract_status_history FROM sairo_operator_runtime",
        "GRANT TRUNCATE ON public.task TO sairo_member_runtime",
        "GRANT SELECT ON public.contract_notice_timing TO sairo_member_runtime WITH"
            + " GRANT OPTION",
        "GRANT SELECT ON public.contract_notice_timing TO sairo_operator_runtime WITH"
            + " GRANT OPTION",
        "GRANT UPDATE (lead_days) ON public.contract_notice_timing TO"
            + " sairo_member_runtime WITH GRANT OPTION"
      })
  void 검증_SQL은_기본값이나_제약이나_권한이_달라지면_통과하지_않는다(String change) throws Exception {
    assertRejectsChange(VERIFY, change);
  }

  @Test
  void 배포하는_색인_SQL은_없는_색인을_모두_다시_만든다() throws Exception {
    Pattern create = Pattern.compile("^CREATE INDEX CONCURRENTLY IF NOT EXISTS (\\w+) .*");
    List<Matcher> builds =
        Files.readString(DEPLOYED.resolve("build-v150.sql"))
            .lines()
            .map(create::matcher)
            .filter(Matcher::matches)
            .toList();
    assertThat(builds).hasSize(2);
    try {
      for (Matcher build : builds) {
        admin("DROP INDEX public." + build.group(1));
        assertThat(verified(VERIFY)).isFalse();
      }
    } finally {
      for (Matcher build : builds) {
        admin(build.group());
      }
    }
    assertThat(verified(VERIFY)).isTrue();
  }

  @Test
  void 회원_권한으로_일정을_바꾸고_운영_권한으로_업무와_알림을_만든다() throws Exception {
    long[] contract = new long[1];
    as(
        MEMBER,
        () -> {
          mockMvc
              .perform(
                  jsonPutAs(
                      "/api/offices/current/contract-notice-timings/BALANCE",
                      "{\"leadDays\":[7]}",
                      ownerCookie,
                      null))
              .andExpect(status().isOk());
          contract[0] = createJeonse(property, today().plusDays(7), today().plusYears(2));
          long schedule =
              AuthFlowSupport.json(
                      mockMvc
                          .perform(
                              jsonPostAs(
                                  "/api/contracts/" + contract[0] + "/payment-schedules",
                                  "{\"installmentType\":\"BALANCE\",\"sequenceNo\":1,"
                                      + "\"scheduledDate\":\""
                                      + today().plusDays(7)
                                      + "\",\"scheduledAmount\":1000000}",
                                  ownerCookie))
                          .andExpect(status().isCreated())
                          .andReturn())
                  .get("scheduleId")
                  .longValue();
          mockMvc
              .perform(
                  jsonPostAs(
                      "/api/payment-schedules/" + schedule + "/transactions",
                      "{\"actualAmount\":1000000,\"actualDate\":\"" + today() + "\"}",
                      ownerCookie))
              .andExpect(status().isCreated());
        });
    jdbcTemplate.update(
        "INSERT INTO contract_payment_schedule (contract_id, installment_type, sequence_no,"
            + " scheduled_date, scheduled_amount) VALUES (?, 'BALANCE', 2, ?, 500000)",
        contract[0],
        Date.valueOf(today().plusDays(7)));
    jdbcTemplate.update(
        "DELETE FROM task WHERE source_id = ? AND source_type = 'CONTRACT_MOVE_IN'", contract[0]);

    as(
        OPERATOR,
        () -> {
          assertThat(followupService.createExtendedDue()).isEqualTo(1);
          expiryNotices.publishDue();
          assertThat(scheduleNotices.publishDue()).isPositive();
        });

    assertThat(text("SELECT settlement_status FROM contract WHERE id = ?", contract[0]))
        .isEqualTo("PARTIAL");
    assertThat(
            longValue(
                "SELECT count(*) FROM task WHERE source_id = ? AND status = 'TODO' AND source_type"
                    + " IN ('CONTRACT_BALANCE','CONTRACT_MOVE_IN')",
                contract[0]))
        .isEqualTo(2);
  }
}
