package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPatch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.office.service.OfficeRegistrationNotices;
import com.sairo.be.global.port.OfficeDirectory;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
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
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
@TestPropertySource(properties = "sairo.office.registration-result-notice.enabled=true")
class OfficeContactRuntimeRoleIntegrationTest extends AuthIntegrationTestBase {

  private static final int MIGRATION = 161;

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @Autowired private OfficeDirectory officeDirectory;
  @Autowired private OfficeRegistrationNotices registrationNotices;
  @Autowired private TransactionTemplate transaction;

  private DeployedRoles roles;
  private TestData.Staff owner;
  private Cookie ownerCookie;

  @BeforeEach
  void applyRoles() throws Exception {
    roles = new DeployedRoles(postgres);
    roles.apply();
    owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    ownerCookie =
        sessions.cookie(
            sessions.createMemberSession(owner.principal(), Instant.now(), Instant.now()));
  }

  @AfterEach
  void removeRoles() throws Exception {
    roles.remove();
  }

  @Test
  void 검증_SQL은_열과_제약과_권한이_하나라도_다르면_거절한다() throws Exception {
    List<String> all = List.of("SELECT", "INSERT", "UPDATE", "DELETE");
    List<String> changes = new ArrayList<>(DeployedRoles.privilegeDrift("public.office", all, all));
    String alter = "ALTER TABLE public.office ALTER business_contact_phone ";
    changes.remove("GRANT UPDATE (id) ON public.office TO " + DeployedRoles.MEMBER);
    changes.remove("GRANT UPDATE (id) ON public.office TO " + DeployedRoles.OPERATOR);
    changes.addAll(
        List.of(
            "GRANT UPDATE (business_contact_phone) ON public.office TO " + DeployedRoles.OPERATOR,
            alter + "TYPE varchar(20)",
            alter + "SET DEFAULT ''",
            "ALTER TABLE public.office ADD CHECK (business_contact_phone <> '') NOT VALID",
            "ALTER TABLE public.office DROP business_contact_phone",
            "CREATE INDEX extra ON public.office (business_contact_phone)",
            "CREATE INDEX extra ON public.office (lower(business_contact_phone))",
            "CREATE INDEX extra ON public.office (id) WHERE business_contact_phone IS NULL",
            "ALTER TABLE public.notification DROP CONSTRAINT notification_notification_type_check",
            "DROP INDEX public.ix_task_related_property",
            "DROP INDEX public.ix_visit_contact_record_office_property",
            "DROP INDEX public.ix_task_related_property; CREATE INDEX ix_task_related_property ON"
                + " public.task (related_property_id)",
            "DROP INDEX public.ix_visit_contact_record_office_property; CREATE INDEX"
                + " ix_visit_contact_record_office_property ON public.visit_contact_record"
                + " (property_id) WHERE property_id IS NOT NULL",
            "UPDATE pg_index SET indisvalid = false WHERE indexrelid ="
                + " 'public.ix_task_related_property'::regclass"));
    for (String table :
        List.of(
            "contract",
            "customer_property_interest",
            "property_access_approval",
            "visit_property_apply_grant")) {
      changes.add("DROP INDEX public.ix_" + table + "_property");
    }
    roles.assertVerifyRejects(MIGRATION, changes);
  }

  private void assertCurrentUser(String role) {
    assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class)).isEqualTo(role);
  }

  @Test
  void 업무_연락처는_회원_서버가_바꾸고_운영_서버가_읽으며_값이_있으면_되돌리지_않는다() throws Exception {
    assertThat(roles.verified(MIGRATION)).isTrue();
    roles.rehearseRollback(MIGRATION);

    RuntimeRoleDataSource.as(
        dataSource,
        DeployedRoles.MEMBER,
        () -> {
          assertCurrentUser(DeployedRoles.MEMBER);
          mockMvc
              .perform(
                  jsonPatch(
                          "/api/offices/current",
                          "{\"businessContactPhone\":\"02-700-0001\"}",
                          ownerCookie)
                      .header("If-Match", "1"))
              .andExpect(status().isOk());
        });
    RuntimeRoleDataSource.as(
        dataSource,
        DeployedRoles.OPERATOR,
        () ->
            transaction.executeWithoutResult(
                status -> {
                  assertThat(
                          officeDirectory.find(owner.office().getId()).orElseThrow().contactPhone())
                      .isEqualTo("02-700-0001");
                  assertCurrentUser(DeployedRoles.OPERATOR);
                }));

    assertThatThrownBy(() -> roles.rehearseRollback(MIGRATION))
        .hasMessageContaining("preserve the schema");
    roles.admin("REVOKE UPDATE ON public.office FROM " + DeployedRoles.MEMBER);
    assertThat(roles.verified(MIGRATION)).isFalse();
  }

  @Test
  void 운영_서버가_남긴_심사_결과를_신청자가_회원_서버의_계정_알림에서_본다() throws Exception {
    RuntimeRoleDataSource.as(
        dataSource,
        DeployedRoles.OPERATOR,
        () ->
            transaction.executeWithoutResult(
                status -> {
                  registrationNotices.rejected(owner.user().getId(), 1L);
                  assertCurrentUser(DeployedRoles.OPERATOR);
                }));
    RuntimeRoleDataSource.as(
        dataSource,
        DeployedRoles.MEMBER,
        () -> {
          assertCurrentUser(DeployedRoles.MEMBER);
          mockMvc
              .perform(get("/api/me/notifications").cookie(ownerCookie))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.items.length()").value(1))
              .andExpect(jsonPath("$.items[0].type").value("OFFICE_REVIEW"));
        });
  }
}
