package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.contract.checklist-enabled=true")
class ContractChecklistRuntimeRoleIntegrationTest extends ContractRuntimeRoleTestBase {

  private static final Path VERIFY = DEPLOYED.resolve("verify-v165.sql");

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '"',
      value = {
        "contract_checklist_setting|PRIMARY KEY (office_id, item_kind)"
            + "|PRIMARY KEY (item_kind, office_id)",
        "contract_checklist_setting|REFERENCES office(id) ON DELETE CASCADE|REFERENCES office(id)",
        "contract_checklist_setting|REFERENCES office_membership(id, office_id)"
            + "|REFERENCES office_membership(id, office_id) ON DELETE CASCADE",
        "contract_checklist_setting|'MOVE_OUT'::character varying|'OTHER'::character varying",
        "contract_checklist_record|(contract_id, item_kind, version)"
            + "|(item_kind, contract_id, version)",
        "contract_checklist_record|REFERENCES contract(id, office_id) ON DELETE CASCADE"
            + "|REFERENCES contract(id, office_id)",
        "contract_checklist_record|REFERENCES office_membership(id, office_id)"
            + "|REFERENCES office_membership(id, office_id) ON DELETE CASCADE",
        "contract_checklist_record|'MOVE_OUT'::character varying|'OTHER'::character varying",
        "contract_checklist_record|version > 1|version > 0",
        "contract_checklist_record|'NOT_APPLICABLE'::character varying|'OTHER'::character varying"
      })
  void 검증_SQL은_제약_정의가_하나라도_다르면_통과하지_않는다(String table, String part, String changed)
      throws Exception {
    assertRejectsConstraint(VERIFY, table, part, changed);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ALTER TABLE public.contract_checklist_setting ALTER COLUMN active SET DEFAULT true",
        "ALTER TABLE public.contract_checklist_record ALTER COLUMN recorded_at SET DEFAULT"
            + " now()",
        "GRANT SELECT (active) ON public.contract_checklist_setting TO PUBLIC",
        "GRANT SELECT (status) ON public.contract_checklist_record TO PUBLIC",
        "GRANT UPDATE ON public.contract_checklist_record TO sairo_member_runtime",
        "GRANT SELECT ON public.contract_checklist_setting TO sairo_operator_runtime",
        "GRANT INSERT ON public.contract_checklist_setting TO sairo_member_runtime WITH"
            + " GRANT OPTION",
        "GRANT SELECT ON public.contract_checklist_record TO sairo_operator_runtime WITH"
            + " GRANT OPTION",
        "GRANT INSERT (status) ON public.contract_checklist_record TO sairo_member_runtime"
            + " WITH GRANT OPTION"
      })
  void 검증_SQL은_기본값이나_권한이_다르면_통과하지_않는다(String change) throws Exception {
    assertRejectsChange(VERIFY, change);
  }

  @Test
  void 배포하는_색인_SQL은_없는_색인을_다시_만든다() throws Exception {
    String build =
        Files.readString(DEPLOYED.resolve("build-v165.sql"))
            .lines()
            .filter(line -> line.startsWith("CREATE INDEX CONCURRENTLY IF NOT EXISTS "))
            .reduce((first, second) -> first + second)
            .orElseThrow();
    admin("DROP INDEX public.ix_contract_list_manager_created");
    try {
      assertThat(verified(VERIFY)).isFalse();
    } finally {
      admin(build);
    }
    assertThat(verified(VERIFY)).isTrue();
  }

  @Test
  void 회원_권한으로_확인_항목을_켜고_기록한다() throws Exception {
    long contractId = createJeonse(property, today().plusDays(10), today().plusYears(2));
    as(
        MEMBER,
        () -> {
          for (String kinds : new String[] {"[]", "[\"MOVE_OUT\"]"}) {
            mockMvc
                .perform(
                    jsonPutAs(
                        "/api/offices/current/contract-checklist",
                        "{\"activeKinds\":" + kinds + "}",
                        ownerCookie,
                        null))
                .andExpect(status().isOk());
          }
          mockMvc
              .perform(
                  jsonPutAs(
                      "/api/contracts/" + contractId + "/checklist/MOVE_OUT",
                      "{\"status\":\"DONE\"}",
                      ownerCookie,
                      1L))
              .andExpect(status().isOk());
        });
    assertThat(
            longValue(
                "SELECT count(*) FROM contract_checklist_record WHERE contract_id = ?", contractId))
        .isEqualTo(1);
  }
}
