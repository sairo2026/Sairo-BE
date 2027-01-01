package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
class LoginLinkRuntimeRoleIntegrationTest extends AuthIntegrationTestBase {

  private static final int MIGRATION = 157;
  private static final String TRIGGER = "clear_stale_login_link_time";
  private static final String FUNCTION = "public.sairo_clear_stale_login_link_time()";

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  private DeployedRoles roles;

  @BeforeEach
  void applyRoles() throws Exception {
    roles = new DeployedRoles(postgres);
    roles.apply();
  }

  @AfterEach
  void removeRoles() throws Exception {
    roles.remove();
  }

  @Test
  void 검증_SQL은_열과_제약과_방아쇠와_함수와_권한이_하나라도_다르면_거절한다() throws Exception {
    List<String> changes = new ArrayList<>();
    for (String role : List.of(DeployedRoles.MEMBER, DeployedRoles.OPERATOR)) {
      for (String needed : List.of("SELECT", "INSERT", "UPDATE", "DELETE")) {
        changes.add("REVOKE " + needed + " ON public.app_user FROM " + role);
      }
      for (String extra : List.of("TRUNCATE", "REFERENCES", "TRIGGER", "MAINTAIN")) {
        changes.add("GRANT " + extra + " ON public.app_user TO " + role);
      }
      changes.add("GRANT SELECT ON public.app_user TO " + role + " WITH GRANT OPTION");
      changes.add("GRANT UPDATE (email_linked_at) ON public.app_user TO " + role);
      changes.add("GRANT EXECUTE ON FUNCTION " + FUNCTION + " TO " + role);
    }
    changes.add("GRANT SELECT ON public.app_user TO PUBLIC");
    changes.add("GRANT EXECUTE ON FUNCTION " + FUNCTION + " TO PUBLIC");

    changes.add("ALTER TABLE public.app_user ALTER signup_privacy_version TYPE varchar(30)");
    changes.add("ALTER TABLE public.app_user ALTER email_linked_at SET DEFAULT now()");
    changes.add("ALTER TABLE public.app_user ALTER kakao_linked_at SET NOT NULL");
    changes.add("ALTER TABLE public.app_user ADD CHECK (signup_privacy_version <> '') NOT VALID");

    changes.add("ALTER FUNCTION " + FUNCTION + " SECURITY DEFINER");
    changes.add("ALTER FUNCTION " + FUNCTION + " RESET search_path");
    changes.add(
        "CREATE OR REPLACE FUNCTION "
            + FUNCTION
            + " RETURNS trigger LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp"
            + " AS 'BEGIN RETURN NEW; END;'");

    changes.add("CREATE UNIQUE INDEX extra ON public.app_user (signup_privacy_version)");
    changes.add("CREATE UNIQUE INDEX extra ON public.app_user (lower(signup_privacy_version))");
    changes.add(
        "CREATE UNIQUE INDEX extra ON public.app_user (account_status) WHERE kakao_linked_at IS NOT"
            + " NULL");
    changes.add("CREATE INDEX extra ON public.app_user (email_linked_at)");

    changes.add("ALTER TABLE public.app_user DISABLE TRIGGER " + TRIGGER);
    changes.add("ALTER TABLE public.app_user ENABLE ALWAYS TRIGGER " + TRIGGER);
    changes.add("ALTER TABLE public.app_user ENABLE REPLICA TRIGGER " + TRIGGER);
    String when = "WHEN (OLD.email_linked_at IS NOT NULL OR OLD.kakao_linked_at IS NOT NULL)";
    String columns = "UPDATE OF email, password_hash, kakao_provider_key, kakao_unlinked_at";
    changes.add(retrigger("AFTER " + columns, when));
    changes.add(retrigger("BEFORE UPDATE OF email, password_hash", when));
    changes.add(retrigger("BEFORE " + columns, ""));
    changes.add(retrigger("BEFORE " + columns, "WHEN (OLD.email_linked_at IS NOT NULL)"));
    changes.add(
        "CREATE TRIGGER again BEFORE UPDATE ON public.app_user FOR EACH ROW EXECUTE FUNCTION "
            + FUNCTION);

    roles.assertVerifyRejects(MIGRATION, changes);
    assertThat(roles.verifiedAfter(MIGRATION, retrigger("BEFORE " + columns, when))).isTrue();
  }

  private static String retrigger(String event, String when) {
    return "DROP TRIGGER "
        + TRIGGER
        + " ON public.app_user; CREATE TRIGGER "
        + TRIGGER
        + " "
        + event
        + " ON public.app_user FOR EACH ROW "
        + when
        + " EXECUTE FUNCTION "
        + FUNCTION;
  }

  @Test
  void 되돌리기는_기록이_없을_때만_끝까지_실행된다() throws Exception {
    roles.rehearseRollback(MIGRATION);
    assertThat(roles.verified(MIGRATION)).isTrue();

    AppUser user = saveEmailUser("recorded@example.com", "010-7400-0002");
    jdbcTemplate.update(
        "UPDATE app_user SET signup_privacy_version = '1.0' WHERE id = ?", user.getId());
    assertThatThrownBy(() -> roles.rehearseRollback(MIGRATION))
        .hasMessageContaining("preserve the schema");
  }

  @Test
  void 두_서버의_권한으로_연결_시각을_읽고_연결을_풀면_시각도_비운다() throws Exception {
    AppUser user = saveEmailUser("linked@example.com", "010-7400-0001");
    Instant linkedAt = Instant.parse("2026-12-30T01:00:00Z");
    for (String role : new String[] {DeployedRoles.MEMBER, DeployedRoles.OPERATOR}) {
      RuntimeRoleDataSource.as(
          dataSource,
          role,
          () -> {
            assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class))
                .isEqualTo(role);
            jdbcTemplate.update(
                "UPDATE app_user SET kakao_provider_key = ?, kakao_unlinked_at = NULL,"
                    + " kakao_linked_at = ? WHERE id = ?",
                "key-" + role,
                Timestamp.from(linkedAt),
                user.getId());
            mockMvc
                .perform(get("/api/me").cookie(kakaoSessionFor(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kakaoLinkedAt").isNotEmpty());
            jdbcTemplate.update(
                "UPDATE app_user SET kakao_unlinked_at = now() WHERE id = ?", user.getId());
            assertThat(
                    jdbcTemplate.queryForObject(
                        "SELECT kakao_linked_at IS NULL FROM app_user WHERE id = ?",
                        Boolean.class,
                        user.getId()))
                .isTrue();
          });
    }
  }
}
