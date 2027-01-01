package com.sairo.be.domain.office.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeCoOwnerRepository;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.RuntimeRoles;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@TestPropertySource(properties = "sairo.office.co-owner-enabled=true")
class CoOwnerRuntimeRoleIntegrationTest extends PropertyIntegrationTestBase {

  private static final int TABLE_MIGRATION = 159;
  private static final int CHECK_MIGRATION = 160;
  private static final String CO_OWNERS = "/api/offices/current/co-owners/";
  private static final String CONSENT = "office_subprocessing_consent_event";
  private static final String ROLE_CHECK = CONSENT + "_recorded_role_check";

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private OfficeCoOwnerRepository coOwners;

  private RuntimeRoles roles;
  private TestData.Staff owner;
  private TestData.Staff partner;
  private Cookie ownerCookie;

  @BeforeEach
  void applyRoles() throws Exception {
    roles = new RuntimeRoles(postgres, dataSource);
    roles.apply();
    owner = newStaff(OfficeMembershipRole.OWNER);
    partner = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    ownerCookie = cookieOf(owner);
  }

  @AfterEach
  void removeRoles() throws Exception {
    roles.remove();
  }

  private void grant() throws Exception {
    grantStepUp(ownerCookie);
    mockMvc
        .perform(
            jsonPutAs(
                CO_OWNERS + partner.membership().getId(),
                "{\"permissions\":[\"STAFF\",\"CONSENT\"]}",
                ownerCookie,
                null))
        .andExpect(status().isOk());
  }

  private int recordConsent() {
    return jdbcTemplate.update(
        "INSERT INTO office_subprocessing_consent_event (office_id, purpose_code,"
            + " requirement_type, event_type, notice_version, provider_list_version,"
            + " notice_sha256, provider_list_sha256, copy_version, copy_sha256,"
            + " recorded_by_user_id, recorded_by_membership_id, recorded_role, recorded_at)"
            + " VALUES (?, 'SERVICE_INFRA', 'REQUIRED', 'CONSENT', '1', '1', repeat('a', 64),"
            + " repeat('b', 64), '1', repeat('c', 64), ?, ?, 'CO_OWNER', now())",
        owner.office().getId(),
        partner.user().getId(),
        partner.membership().getId());
  }

  @Test
  void 검증_SQL은_표와_함수와_방아쇠와_권한이_하나라도_다르면_거절하고_되돌려_볼_수_있다() throws Exception {
    roles.rehearseRollback(TABLE_MIGRATION);

    String table = "public.office_co_owner";
    List<String> changes =
        new ArrayList<>(
            RuntimeRoles.privilegeDrift(
                table, List.of("SELECT", "INSERT", "UPDATE"), List.of("SELECT", "DELETE")));
    changes.addAll(RuntimeRoles.sequenceDrift(table + "_id_seq"));
    String alter = "ALTER TABLE " + table + " ";
    String check = "public.office_co_owner_uninterrupted(bigint, timestamptz)";
    String guard = "public." + CONSENT + "_guard()";
    String consent = "ALTER TABLE public." + CONSENT + " ";
    String trigger = "trg_" + CONSENT + "_guard";
    changes.addAll(
        List.of(
            alter + "ADD note text",
            alter + "ALTER version DROP DEFAULT",
            alter + "ALTER granted_at DROP NOT NULL",
            alter + "DROP CONSTRAINT office_co_owner_status_check",
            alter + "DROP CONSTRAINT office_co_owner_granted_by_membership_id_fkey",
            alter + "ADD CHECK (version < 9)",
            "DROP INDEX public.uq_office_co_owner_live",
            "DROP INDEX public.uq_office_co_owner_live; CREATE INDEX uq_office_co_owner_live ON "
                + table
                + " (membership_id) WHERE status <> 'ENDED'",
            "DROP INDEX public.ix_office_membership_status_history_membership",
            "ALTER FUNCTION " + check + " VOLATILE",
            "ALTER FUNCTION " + check + " SECURITY DEFINER",
            "REVOKE EXECUTE ON FUNCTION " + check + " FROM " + RuntimeRoles.MEMBER,
            "REVOKE EXECUTE ON FUNCTION " + check + " FROM " + RuntimeRoles.OPERATOR,
            "GRANT EXECUTE ON FUNCTION " + check + " TO PUBLIC",
            "CREATE OR REPLACE FUNCTION public.office_co_owner_uninterrupted(member_id bigint,"
                + " since timestamptz) RETURNS boolean LANGUAGE sql STABLE AS 'SELECT true'",
            "ALTER FUNCTION " + guard + " SECURITY DEFINER",
            "CREATE OR REPLACE FUNCTION "
                + guard
                + " RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END;'"));
    changes.addAll(
        List.of(
            consent + "DISABLE TRIGGER " + trigger,
            "DROP TRIGGER "
                + trigger
                + " ON public."
                + CONSENT
                + "; CREATE TRIGGER "
                + trigger
                + " BEFORE INSERT ON public."
                + CONSENT
                + " FOR EACH ROW EXECUTE FUNCTION "
                + guard,
            consent + "DROP CONSTRAINT " + ROLE_CHECK));
    roles.assertVerifyRejects(TABLE_MIGRATION, changes);
    roles.assertVerifyRejects(
        CHECK_MIGRATION,
        List.of(
            consent
                + "DROP CONSTRAINT "
                + ROLE_CHECK
                + ", ADD CONSTRAINT "
                + ROLE_CHECK
                + " CHECK (recorded_role IN ('OWNER', 'CO_OWNER', 'AGENT'))"));
  }

  @Test
  void 기존_동의_기록까지_확인하지_않으면_검증을_통과하지_않는다() throws Exception {
    String table = "ALTER TABLE public." + CONSENT + " ";
    roles.admin(
        table
            + "DROP CONSTRAINT "
            + ROLE_CHECK
            + ", ADD CONSTRAINT "
            + ROLE_CHECK
            + " CHECK (recorded_role IN ('OWNER', 'CO_OWNER')) NOT VALID");
    try {
      assertThat(roles.verified(TABLE_MIGRATION)).isTrue();
      assertThat(roles.verified(CHECK_MIGRATION)).isFalse();
    } finally {
      roles.admin(table + "VALIDATE CONSTRAINT " + ROLE_CHECK);
    }
    assertThat(roles.verified(CHECK_MIGRATION)).isTrue();
  }

  @Test
  void 회원_서버_권한으로_지정하고_동의를_남기고_해제한다() throws Exception {
    roles.as(
        RuntimeRoles.MEMBER,
        () -> {
          grant();
          assertThat(recordConsent()).isEqualTo(1);
          mockMvc
              .perform(deleteAs(CO_OWNERS + partner.membership().getId(), ownerCookie))
              .andExpect(status().isNoContent());
          assertThat(coOwners.find(owner.office().getId(), partner.membership().getId())).isEmpty();
          assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM office_co_owner"))
              .isInstanceOf(DataAccessException.class);
        });
    assertThatThrownBy(() -> roles.rehearseRollback(TABLE_MIGRATION))
        .hasMessageContaining("preserve the schema");
  }

  @Test
  void 운영_서버_권한으로는_권한을_확인하고_사무소_파기_때_지우기만_한다() throws Exception {
    grant();
    roles.as(
        RuntimeRoles.OPERATOR,
        () -> {
          assertThat(coOwners.find(owner.office().getId(), partner.membership().getId()))
              .isPresent();
          assertThatThrownBy(() -> coOwners.end(partner.membership().getId(), Instant.now()))
              .isInstanceOf(DataAccessException.class);
          assertThat(
                  jdbcTemplate.update(
                      "DELETE FROM office_co_owner WHERE office_id = ?", owner.office().getId()))
              .isEqualTo(1);
        });
  }
}
