package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoles;
import java.sql.Timestamp;
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
class LoginLinkRuntimeRoleIntegrationTest extends AuthIntegrationTestBase {

  private static final int MIGRATION = 157;
  private static final String TRIGGER = "clear_stale_login_link_time";

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  private RuntimeRoles roles;

  @BeforeEach
  void applyRoles() throws Exception {
    roles = new RuntimeRoles(postgres, dataSource);
    roles.apply();
  }

  @AfterEach
  void removeRoles() throws Exception {
    roles.remove();
  }

  @Test
  void 검증_SQL은_열과_방아쇠와_권한이_맞을_때만_통과한다() throws Exception {
    assertThat(roles.verified(MIGRATION)).isTrue();

    roles.admin("ALTER TABLE public.app_user DISABLE TRIGGER " + TRIGGER);
    try {
      assertThat(roles.verified(MIGRATION)).isFalse();
    } finally {
      roles.admin("ALTER TABLE public.app_user ENABLE TRIGGER " + TRIGGER);
    }
    assertThat(roles.verified(MIGRATION)).isTrue();

    roles.admin("REVOKE UPDATE ON public.app_user FROM " + RuntimeRoles.MEMBER);
    assertThat(roles.verified(MIGRATION)).isFalse();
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
    for (String role : new String[] {RuntimeRoles.MEMBER, RuntimeRoles.OPERATOR}) {
      roles.as(
          role,
          () -> {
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
