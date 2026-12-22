package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

class DatabaseRuntimePolicyTest {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final String MIGRATOR = "boundary_migrator";

  @Test
  void restrictsDirectLoginsAndPreservesSharedWorkOnV52() throws Exception {
    try (var postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))) {
      postgres.start();
      String password = UUID.randomUUID().toString();
      try (var admin = connect(postgres, postgres.getUsername(), postgres.getPassword())) {
        for (String role : new String[] {MEMBER, OPERATOR, MIGRATOR}) {
          execute(admin, "CREATE ROLE " + role + " LOGIN NOINHERIT PASSWORD '" + password + "'");
        }
        execute(admin, "ALTER DATABASE " + postgres.getDatabaseName() + " OWNER TO " + MIGRATOR);
        execute(
            admin,
            "REVOKE CREATE, TEMP ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
      }
      Flyway.configure()
          .dataSource(postgres.getJdbcUrl(), MIGRATOR, password)
          .target("52")
          .load()
          .migrate();

      try (var migrator = connect(postgres, MIGRATOR, password);
          var member = connect(postgres, MEMBER, password);
          var operator = connect(postgres, OPERATOR, password)) {
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v52.sql")));
        verifyAcl(member, operator);
        verifySharedTransactions(member, operator);
        execute(migrator, "CREATE TABLE public.boundary_future_object (id integer)");
        denied(member, "SELECT * FROM public.boundary_future_object");
        denied(operator, "SELECT * FROM public.boundary_future_object");
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/rollback-v52.sql")));
        denied(member, "SELECT id, name FROM public.operator_account");
        denied(operator, "SELECT id FROM public.privacy_request");
        assertThat(
                read(migrator, "SELECT count(*) FROM public.flyway_schema_history WHERE success"))
            .isEqualTo("52");
        assertThat(read(migrator, "SELECT count(*) FROM public.privacy_request")).isEqualTo("1");
      }
    }
  }

  @Test
  void grantsOnlyTheIntendedAccessToTheCommerceTablesOnTheLatestSchema() throws Exception {
    try (var postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))) {
      postgres.start();
      String password = UUID.randomUUID().toString();
      try (var admin = connect(postgres, postgres.getUsername(), postgres.getPassword())) {
        for (String role : new String[] {MEMBER, OPERATOR, MIGRATOR}) {
          execute(admin, "CREATE ROLE " + role + " LOGIN NOINHERIT PASSWORD '" + password + "'");
        }
        execute(admin, "ALTER DATABASE " + postgres.getDatabaseName() + " OWNER TO " + MIGRATOR);
        execute(
            admin,
            "REVOKE CREATE, TEMP ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
      }
      Flyway.configure().dataSource(postgres.getJdbcUrl(), MIGRATOR, password).load().migrate();

      try (var migrator = connect(postgres, MIGRATOR, password);
          var member = connect(postgres, MEMBER, password);
          var operator = connect(postgres, OPERATOR, password)) {
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v52.sql")));
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-trusted-devices.sql")));
        denied(member, "SELECT * FROM public.billing_flat_rate_contract");
        denied(operator, "SELECT * FROM public.billing_launch_promotion_policy_revision");
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v54-v56.sql")));
        denied(member, "SELECT * FROM public.billing_flat_rate_paid_consent");
        denied(
            member,
            "SELECT internal_description FROM public.billing_launch_promotion_policy_revision");
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v57.sql")));
        execute(member, "SELECT * FROM public.billing_flat_rate_paid_consent WHERE false");
        execute(operator, "SELECT * FROM public.billing_flat_rate_paid_consent WHERE false");
        denied(member, "DELETE FROM public.billing_flat_rate_paid_consent WHERE false");
        denied(
            member,
            "UPDATE public.billing_flat_rate_paid_consent SET statement_text = 'x' WHERE false");
        denied(
            operator,
            "INSERT INTO public.billing_flat_rate_paid_consent (id) VALUES (gen_random_uuid())");
        denied(operator, "TRUNCATE TABLE public.billing_flat_rate_paid_consent");

        execute(member, "SELECT * FROM public.billing_flat_rate_contract WHERE false");
        execute(operator, "SELECT * FROM public.billing_flat_rate_contract WHERE false");
        execute(
            member,
            "SELECT id, action, effective_at, joined_from, joined_through, free_months, capacity,"
                + " public_title, public_description, proposed_by_operator_id, approved_at"
                + " FROM public.billing_launch_promotion_policy_revision WHERE false");
        execute(member, "SELECT count(*) FROM public.billing_launch_promotion_policy_revision");
        denied(member, "SELECT * FROM public.billing_launch_promotion_policy_revision WHERE false");
        for (String hidden :
            new String[] {
              "internal_description", "evidence_reference", "approved_by_operator_id", "proposed_at"
            }) {
          denied(
              member, "SELECT " + hidden + " FROM public.billing_launch_promotion_policy_revision");
        }
        execute(
            operator, "SELECT * FROM public.billing_launch_promotion_policy_revision WHERE false");
        denied(member, "DELETE FROM public.billing_flat_rate_contract WHERE false");
        denied(operator, "DELETE FROM public.billing_flat_rate_contract WHERE false");
        denied(
            operator, "UPDATE public.billing_flat_rate_contract SET status = status WHERE false");
        denied(
            operator,
            "INSERT INTO public.billing_flat_rate_contract (id) VALUES (gen_random_uuid())");
        denied(member, "UPDATE public.billing_flat_rate_contract SET status = status WHERE false");
        denied(
            member,
            "UPDATE public.billing_launch_promotion_policy_revision SET action = action"
                + " WHERE false");
        denied(
            member,
            "INSERT INTO public.billing_launch_promotion_policy_revision (action) VALUES ('END')");
        denied(operator, "DELETE FROM public.billing_launch_promotion_policy_revision WHERE false");
        denied(operator, "TRUNCATE TABLE public.billing_launch_promotion_policy_revision");
        assertThat(
                read(
                    operator,
                    "SELECT has_sequence_privilege(pg_get_serial_sequence("
                        + "'public.billing_launch_promotion_policy_revision', 'id'), 'USAGE')"))
            .isEqualTo("t");
        assertThat(
                read(
                    member,
                    "SELECT has_sequence_privilege(pg_get_serial_sequence("
                        + "'public.billing_launch_promotion_policy_revision', 'id'), 'USAGE')"))
            .isEqualTo("f");

        denied(member, "SELECT count(*) FROM public.billing_launch_paid_promotion_claim");
        denied(operator, "SELECT count(*) FROM public.billing_promotion_issuance_revision");
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v61.sql")));
        execute(
            member,
            "SELECT id, program_code, action, effective_at, application_starts_at,"
                + " application_ends_at, first_payment_discount_percent,"
                + " free_months_after_first_payment, eligible_plan_codes, capacity,"
                + " first_payment_deadline_at, exclude_special_targets, public_visible,"
                + " public_title, public_description, proposed_by_operator_id, approved_at"
                + " FROM public.billing_launch_paid_promotion_policy_revision WHERE false");
        for (String hidden :
            new String[] {
              "internal_description", "evidence_reference", "approved_by_operator_id", "proposed_at"
            }) {
          denied(
              member,
              "SELECT " + hidden + " FROM public.billing_launch_paid_promotion_policy_revision");
        }
        denied(member, "SELECT count(*) FROM public.billing_promotion_issuance_revision");
        execute(member, "SELECT * FROM public.billing_launch_paid_promotion_claim WHERE false");
        execute(member, "SELECT * FROM public.billing_launch_paid_promotion_benefit WHERE false");
        denied(member, "DELETE FROM public.billing_launch_paid_promotion_claim WHERE false");
        denied(
            member,
            "UPDATE public.billing_launch_paid_promotion_benefit SET free_months = 0 WHERE false");
        denied(
            member,
            "UPDATE public.billing_launch_paid_promotion_policy_revision SET capacity = 1"
                + " WHERE false");
        execute(
            operator,
            "SELECT * FROM public.billing_launch_paid_promotion_policy_revision WHERE false");
        execute(operator, "SELECT * FROM public.billing_promotion_issuance_revision WHERE false");
        execute(operator, "SELECT * FROM public.billing_launch_paid_promotion_claim WHERE false");
        execute(operator, "SELECT * FROM public.billing_launch_paid_promotion_benefit WHERE false");
        denied(
            operator,
            "UPDATE public.billing_launch_paid_promotion_claim SET program_code = 'X'"
                + " WHERE false");
        denied(operator, "DELETE FROM public.billing_launch_paid_promotion_benefit WHERE false");
        denied(operator, "TRUNCATE TABLE public.billing_launch_paid_promotion_policy_revision");
        denied(operator, "DELETE FROM public.billing_promotion_issuance_revision WHERE false");
        for (Connection runtime : new Connection[] {member, operator}) {
          for (String table :
              new String[] {
                "billing_launch_paid_promotion_withdrawal",
                "billing_launch_paid_promotion_benefit_failure"
              }) {
            execute(runtime, "SELECT * FROM public." + table + " WHERE false");
            denied(runtime, "DELETE FROM public." + table + " WHERE false");
            denied(runtime, "UPDATE public." + table + " SET office_id = office_id WHERE false");
          }
          assertThat(
                  read(
                      runtime,
                      "SELECT has_sequence_privilege(pg_get_serial_sequence("
                          + "'public.billing_launch_paid_promotion_benefit_failure', 'id'),"
                          + " 'USAGE')"))
              .isEqualTo("t");
        }
        for (String table :
            new String[] {
              "billing_launch_paid_promotion_policy_revision", "billing_promotion_issuance_revision"
            }) {
          assertThat(
                  read(
                      operator,
                      "SELECT has_sequence_privilege(pg_get_serial_sequence('public."
                          + table
                          + "', 'id'), 'USAGE')"))
              .isEqualTo("t");
          assertThat(
                  read(
                      member,
                      "SELECT has_sequence_privilege(pg_get_serial_sequence('public."
                          + table
                          + "', 'id'), 'USAGE')"))
              .isEqualTo("f");
        }

        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v62.sql")));
        for (Connection runtime : new Connection[] {member, operator}) {
          assertThat(read(runtime, "SELECT public.ops_is_active_representative(0)")).isEqualTo("f");
          assertThat(read(runtime, "SELECT public.billing_promotion_approval_allowed(1, 2)"))
              .isEqualTo("t");
          assertThat(read(runtime, "SELECT public.billing_promotion_approval_allowed(1, 1)"))
              .isEqualTo("f");
        }
        denied(member, "SELECT public.ops_grant_representative(0, 0, 'probe')");
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v64.sql")));
        for (Connection runtime : new Connection[] {member, operator}) {
          execute(runtime, "SELECT id FROM public.visit_contact_record WHERE false");
          execute(runtime, "DELETE FROM public.visit_contact_record WHERE false");
          denied(runtime, "UPDATE public.visit_contact_record SET memo = 'x' WHERE false");
          assertThat(
                  read(
                      runtime,
                      "SELECT has_sequence_privilege(pg_get_serial_sequence("
                          + "'public.visit_contact_record', 'id'), 'USAGE')"))
              .isEqualTo("t");
        }
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v76.sql")));
        for (Connection runtime : new Connection[] {member, operator}) {
          execute(runtime, "SELECT id FROM public.office_subprocessing_consent_event WHERE false");
          denied(
              runtime,
              "UPDATE public.office_subprocessing_consent_event SET purpose_code = 'x' WHERE"
                  + " false");
          assertThat(
                  read(
                      runtime,
                      "SELECT has_sequence_privilege(pg_get_serial_sequence("
                          + "'public.office_subprocessing_consent_event', 'id'), 'USAGE')"))
              .isEqualTo("t");
        }
        denied(member, "DELETE FROM public.office_subprocessing_consent_event WHERE false");
        execute(operator, "DELETE FROM public.office_subprocessing_consent_event WHERE false");
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v77.sql")));
        for (Connection runtime : new Connection[] {member, operator}) {
          execute(runtime, "SELECT id FROM public.guest_privacy_consent_event WHERE false");
          denied(
              runtime,
              "UPDATE public.guest_privacy_consent_event SET purpose_code = 'x' WHERE false");
          assertThat(
                  read(
                      runtime,
                      "SELECT has_sequence_privilege(pg_get_serial_sequence("
                          + "'public.guest_privacy_consent_event', 'id'), 'USAGE')"))
              .isEqualTo("t");
        }
        denied(member, "DELETE FROM public.guest_privacy_consent_event WHERE false");
        execute(operator, "DELETE FROM public.guest_privacy_consent_event WHERE false");

        execute(migrator, Files.readString(Path.of("deploy/db-runtime/rollback-v52.sql")));
        denied(member, "SELECT * FROM public.billing_flat_rate_contract");
        denied(
            member,
            "SELECT program_code FROM public.billing_launch_paid_promotion_policy_revision");
        denied(operator, "SELECT * FROM public.billing_launch_paid_promotion_benefit");
        denied(operator, "SELECT * FROM public.billing_launch_promotion_policy_revision");
      }
    }
  }

  @Test
  void grantsOnlyAppendAccessToTheOnsiteApprovalTablesAndEnforcesMakerChecker() throws Exception {
    try (var postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))) {
      postgres.start();
      String password = UUID.randomUUID().toString();
      try (var admin = connect(postgres, postgres.getUsername(), postgres.getPassword())) {
        for (String role : new String[] {MEMBER, OPERATOR, MIGRATOR}) {
          execute(admin, "CREATE ROLE " + role + " LOGIN NOINHERIT PASSWORD '" + password + "'");
        }
        execute(admin, "ALTER DATABASE " + postgres.getDatabaseName() + " OWNER TO " + MIGRATOR);
        execute(
            admin,
            "REVOKE CREATE, TEMP ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
      }
      Flyway.configure().dataSource(postgres.getJdbcUrl(), MIGRATOR, password).load().migrate();

      try (var migrator = connect(postgres, MIGRATOR, password);
          var member = connect(postgres, MEMBER, password);
          var operator = connect(postgres, OPERATOR, password)) {
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v52.sql")));
        denied(operator, "SELECT * FROM public.office_onsite_designation");
        execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-v121.sql")));
        String verifyV121 =
            Files.readString(Path.of("deploy/db-runtime/verify-v121.sql"))
                .replaceFirst("(?s)^SET search_path[^;]*;\\s*", "");
        assertThat(read(migrator, verifyV121)).isEqualTo("t");

        String recorder =
            read(
                migrator,
                "INSERT INTO public.operator_account (kakao_provider_key, name, status,"
                    + " totp_secret_encrypted) VALUES ('onsite-a', '기록자', 'ACTIVE', 'x')"
                    + " RETURNING id");
        String approver =
            read(
                migrator,
                "INSERT INTO public.operator_account (kakao_provider_key, name, status,"
                    + " totp_secret_encrypted) VALUES ('onsite-b', '승인자', 'ACTIVE', 'x')"
                    + " RETURNING id");
        String user =
            read(
                migrator,
                "INSERT INTO public.app_user (name, kakao_provider_key)"
                    + " VALUES ('synthetic', 'test:onsite') RETURNING id");
        String registration =
            read(
                migrator,
                "INSERT INTO public.office_registration (applicant_user_id, entity_type,"
                    + " registration_authority, real_estate_license_number,"
                    + " business_registration_number, requested_office_name,"
                    + " requested_representative_name, requested_representative_phone,"
                    + " requested_address, applicant_registration_relation, status) VALUES ("
                    + user
                    + ", 'INDIVIDUAL', '서울특별시 종로구', 'L-1', '1234567890', '사무소', '대표',"
                    + " '02-123-4567', '주소', 'REPRESENTATIVE', 'DRAFT') RETURNING id");

        String insertDesignation =
            "INSERT INTO public.office_onsite_designation (registration_id, registration_authority,"
                + " real_estate_license_number, business_registration_number, basis, reason_note,"
                + " status, proposed_by_operator_id, proposed_at) VALUES (%s, '서울특별시 종로구', '%s',"
                + " '%s', 'DIRECT_VISIT', '직접 방문', '%s', %s, now())";
        var startsApproved =
            catchThrowableOfType(
                SQLException.class,
                () ->
                    execute(
                        operator,
                        "INSERT INTO public.office_onsite_designation (registration_id,"
                            + " registration_authority, real_estate_license_number,"
                            + " business_registration_number, basis, reason_note, status,"
                            + " proposed_by_operator_id, proposed_at, approved_by_operator_id,"
                            + " approved_at, expires_at) VALUES ("
                            + registration
                            + ", '서울특별시 종로구', 'L-1', '1234567890', 'DIRECT_VISIT', '직접 방문',"
                            + " 'APPROVED', "
                            + recorder
                            + ", now(), "
                            + approver
                            + ", now(), now() + interval '1 day')"));
        assertThat(startsApproved.getSQLState()).isEqualTo("23514");
        var otherTarget =
            catchThrowableOfType(
                SQLException.class,
                () ->
                    execute(
                        operator,
                        insertDesignation.formatted(
                            registration, "L-OTHER", "1234567890", "PROPOSED", recorder)));
        assertThat(otherTarget.getSQLState()).isEqualTo("23514");

        String designation =
            read(
                operator,
                insertDesignation.formatted(registration, "L-1", "1234567890", "PROPOSED", recorder)
                    + " RETURNING id");
        var duplicate =
            catchThrowableOfType(
                SQLException.class,
                () ->
                    execute(
                        operator,
                        insertDesignation.formatted(
                            registration, "L-1", "1234567890", "PROPOSED", approver)));
        assertThat(duplicate.getSQLState()).isEqualTo("23505");

        String approveDesignation =
            "UPDATE public.office_onsite_designation SET status = 'APPROVED',"
                + " approved_by_operator_id = %s, approved_at = now(),"
                + " expires_at = now() + interval '%s' WHERE id = "
                + designation;
        var selfDesignation =
            catchThrowableOfType(
                SQLException.class,
                () -> execute(operator, approveDesignation.formatted(recorder, "30 days")));
        assertThat(selfDesignation.getSQLState()).isEqualTo("23514");
        var tooLong =
            catchThrowableOfType(
                SQLException.class,
                () -> execute(operator, approveDesignation.formatted(approver, "31 days")));
        assertThat(tooLong.getSQLState()).isEqualTo("23514");
        execute(operator, approveDesignation.formatted(approver, "720 hours"));
        denied(
            operator,
            "UPDATE public.office_onsite_designation SET real_estate_license_number = 'L-2'"
                + " WHERE id = "
                + designation);
        denied(operator, "DELETE FROM public.office_onsite_designation WHERE id = " + designation);
        var deleteByOwner =
            catchThrowableOfType(
                SQLException.class,
                () ->
                    execute(
                        migrator,
                        "DELETE FROM public.office_onsite_designation WHERE id = " + designation));
        assertThat(deleteByOwner.getSQLState()).isEqualTo("P0001");
        var extendExpiry =
            catchThrowableOfType(
                SQLException.class,
                () ->
                    execute(
                        migrator,
                        "UPDATE public.office_onsite_designation SET status = 'REVOKED',"
                            + " revoked_by_operator_id = "
                            + recorder
                            + ", revoked_at = now(), revoke_reason = 'x', expires_at = now() WHERE"
                            + " id = "
                            + designation));
        assertThat(extendExpiry.getSQLState()).isEqualTo("P0001");
        var consumeWithoutApproval =
            catchThrowableOfType(
                SQLException.class,
                () ->
                    execute(
                        operator,
                        "UPDATE public.office_onsite_designation SET status = 'CONSUMED',"
                            + " consumed_registration_id = "
                            + registration
                            + ", consumed_at = now() WHERE id = "
                            + designation));
        assertThat(consumeWithoutApproval.getSQLState()).isEqualTo("23514");

        String checkColumns =
            "INSERT INTO public.office_registration_onsite_check (registration_id,"
                + " designation_id, applicant_user_id, recorded_by_operator_id, recorded_at, basis,"
                + " outcome, official_source_type, official_lookup_result, official_checked_at,"
                + " business_status, license_number_verified, business_status_verified,"
                + " representative_authority_verified, identity_verified, official_source_note,"
                + " field_check_note, facts_digest) VALUES ("
                + registration
                + ", "
                + designation
                + ", %s, "
                + recorder
                + ", now(), 'ONSITE_VISIT', 'READY', 'OTHER_OFFICIAL', 'MATCHED', now(),"
                + " 'OPERATING', true, true, %s, true, '근거', '현장', repeat('a', 64))";
        String otherUser =
            read(
                migrator,
                "INSERT INTO public.app_user (name, kakao_provider_key)"
                    + " VALUES ('synthetic-other', 'test:onsite-other') RETURNING id");
        var wrongApplicant =
            catchThrowableOfType(
                SQLException.class,
                () -> execute(operator, checkColumns.formatted(otherUser, "true")));
        assertThat(wrongApplicant.getSQLState()).isEqualTo("23514");
        var notReady =
            catchThrowableOfType(
                SQLException.class, () -> execute(operator, checkColumns.formatted(user, "false")));
        assertThat(notReady.getSQLState()).isEqualTo("23514");
        String check = read(operator, checkColumns.formatted(user, "true") + " RETURNING id");
        denied(operator, "UPDATE public.office_registration_onsite_check SET memo = 'x'");
        denied(operator, "DELETE FROM public.office_registration_onsite_check");
        var updateByOwner =
            catchThrowableOfType(
                SQLException.class,
                () ->
                    execute(
                        migrator, "UPDATE public.office_registration_onsite_check SET memo = 'x'"));
        assertThat(updateByOwner.getSQLState()).isEqualTo("P0001");

        String approvalColumns =
            "INSERT INTO public.office_registration_onsite_approval (registration_id, check_id,"
                + " designation_id, office_id, recorded_by_operator_id, approved_by_operator_id,"
                + " approved_at, basis, result, license_number_verified,"
                + " business_status_verified, representative_authority_verified,"
                + " identity_verified, official_source_note) VALUES ("
                + registration
                + ", "
                + check
                + ", "
                + designation
                + ", %s, "
                + recorder
                + ", %s, now(), 'ONSITE_VISIT', 'APPROVED', true, true, true, true, '근거')";
        var beforeRegistrationApproved =
            catchThrowableOfType(
                SQLException.class,
                () -> execute(operator, approvalColumns.formatted("0", approver)));
        assertThat(beforeRegistrationApproved.getSQLState()).isEqualTo("23514");

        String office =
            read(
                migrator,
                "INSERT INTO public.office (name, entity_type, registration_authority,"
                    + " real_estate_license_number, business_registration_number,"
                    + " representative_name, representative_phone, address) VALUES ('사무소',"
                    + " 'INDIVIDUAL', '서울특별시 종로구', 'L-1', '1234567890', '대표', '02-123-4567',"
                    + " '주소') RETURNING id");
        execute(
            migrator,
            "UPDATE public.office_registration SET status = 'APPROVED', reviewed_at = now(),"
                + " resulting_office_id = "
                + office
                + " WHERE id = "
                + registration);
        var selfApproval =
            catchThrowableOfType(
                SQLException.class,
                () -> execute(operator, approvalColumns.formatted(office, recorder)));
        assertThat(selfApproval.getSQLState()).isEqualTo("23514");
        var wrongOffice =
            catchThrowableOfType(
                SQLException.class,
                () -> execute(operator, approvalColumns.formatted("0", approver)));
        assertThat(wrongOffice.getSQLState()).isEqualTo("23514");
        var approvalWithoutConsume =
            catchThrowableOfType(
                SQLException.class,
                () -> execute(operator, approvalColumns.formatted(office, approver)));
        assertThat(approvalWithoutConsume.getSQLState()).isEqualTo("23514");
        assertThat(
                read(migrator, "SELECT count(*) FROM public.office_registration_onsite_approval"))
            .isEqualTo("0");
        operator.setAutoCommit(false);
        try {
          execute(operator, approvalColumns.formatted(office, approver));
          execute(
              operator,
              "UPDATE public.office_onsite_designation SET status = 'CONSUMED',"
                  + " consumed_registration_id = "
                  + registration
                  + ", consumed_at = now() WHERE id = "
                  + designation);
          operator.commit();
        } finally {
          operator.setAutoCommit(true);
        }
        denied(operator, "UPDATE public.office_registration_onsite_approval SET memo = 'x'");
        denied(operator, "DELETE FROM public.office_registration_onsite_approval");
        denied(operator, "TRUNCATE TABLE public.office_registration_onsite_approval");
        assertThat(read(migrator, verifyV121)).isEqualTo("t");

        for (String table :
            new String[] {
              "office_onsite_designation",
              "office_registration_onsite_check",
              "office_registration_onsite_approval"
            }) {
          denied(member, "SELECT * FROM public." + table);
          denied(member, "INSERT INTO public." + table + " DEFAULT VALUES");
        }
      }
    }
  }

  private static void verifyAcl(Connection member, Connection operator) throws SQLException {
    assertThat(read(member, "SELECT current_user")).isEqualTo(MEMBER);
    assertThat(read(operator, "SELECT current_user")).isEqualTo(OPERATOR);
    execute(member, "SELECT id, name FROM public.operator_account");
    execute(member, "SELECT calendar_date, is_business_day FROM public.ops_business_calendar");
    execute(member, "SELECT offer, approved_at FROM public.billing_launch_promotion_target");
    execute(member, "SELECT * FROM public.email_verification_token");
    execute(member, "SELECT * FROM public.password_reset_token");
    assertThat(read(member, "SELECT public.sairo_lock_promotion_campaign(-1)::text"))
        .isEqualTo("false");
    denied(operator, "SELECT public.sairo_lock_promotion_campaign(-1)");
    execute(operator, "SELECT * FROM public.operator_invitation");
    execute(operator, "SELECT * FROM public.operator_role_assignment");
    denied(member, "SELECT * FROM public.operator_account");
    denied(member, "UPDATE public.operator_account SET name = 'synthetic' WHERE false");
    denied(member, "SELECT * FROM public.operator_invitation");
    denied(member, "SELECT * FROM public.operator_role_assignment");
    denied(member, "SELECT * FROM public.legal_authority_request");
    denied(member, "DELETE FROM public.ops_audit_log WHERE false");
    denied(operator, "UPDATE public.ops_audit_log SET detail = 'changed' WHERE false");
    for (String table :
        new String[] {
          "billing_flat_rate_price_version", "company_service_info", "legal_retention_rule",
          "member_emergency_suspension", "platform_announcement", "policy_document",
          "price_schedule", "promotion_campaign", "terms_catalog"
        }) {
      execute(member, "SELECT * FROM public." + table + " WHERE false");
      denied(member, "DELETE FROM public." + table + " WHERE false");
      assertThat(
              read(
                  member,
                  "SELECT CASE WHEN has_any_column_privilege('public."
                      + table
                      + "', 'INSERT,UPDATE') THEN 'writable' ELSE 'read-only' END"))
          .isEqualTo("read-only");
    }
    denied(member, "SELECT evidence_reference FROM public.billing_launch_promotion_target");
    denied(member, "SELECT reason FROM public.ops_business_calendar");
    denied(
        member, "UPDATE public.billing_launch_promotion_target SET offer = 'GENERAL' WHERE false");
    denied(member, "SET ROLE " + OPERATOR);
    denied(operator, "SELECT * FROM public.email_verification_token");
    denied(operator, "DELETE FROM public.password_reset_token WHERE false");
    denied(operator, "SET ROLE " + MEMBER);

    for (Connection runtime : new Connection[] {member, operator}) {
      denied(runtime, "SET ROLE " + MIGRATOR);
      denied(runtime, "SELECT * FROM public.flyway_schema_history");
      denied(runtime, "CREATE SCHEMA runtime_ddl");
      denied(runtime, "CREATE TABLE public.runtime_ddl (id int)");
      denied(runtime, "CREATE TEMP TABLE runtime_ddl (id int)");
      denied(runtime, "ALTER TABLE public.office ADD COLUMN forbidden int");
      denied(runtime, "ALTER TABLE public.billing_launch_trial_entitlement DISABLE TRIGGER ALL");
      denied(runtime, "TRUNCATE TABLE public.privacy_request");
      denied(runtime, "SELECT setval('public.privacy_request_id_seq', 1)");
    }
  }

  private static void verifySharedTransactions(Connection member, Connection operator)
      throws SQLException {
    member.setAutoCommit(false);
    String requestId =
        read(
            member,
            """
            WITH requester AS (
                INSERT INTO public.app_user (name, kakao_provider_key)
                VALUES ('synthetic', 'test:boundary') RETURNING id
            )
            INSERT INTO public.privacy_request
                (requester_user_id, request_type, identity_status, legal_basis, legal_due_at,
                 internal_due_at, request_scope, status)
            SELECT id, 'ACCESS', 'PENDING', 'synthetic', now(), now(), 'synthetic', 'RECEIVED'
            FROM requester RETURNING id
            """);
    assertThat(read(operator, "SELECT count(*) FROM public.privacy_request")).isEqualTo("0");
    member.commit();
    member.setAutoCommit(true);

    operator.setAutoCommit(false);
    execute(
        operator, "UPDATE public.privacy_request SET status = 'REVIEWING' WHERE id = " + requestId);
    execute(
        operator,
        """
        INSERT INTO public.privacy_request_event
            (privacy_request_id, event_type, new_status, action_detail)
        SELECT id, 'REVIEW', status, 'synthetic' FROM public.privacy_request WHERE id =
        """
            + requestId);
    operator.rollback();
    operator.setAutoCommit(true);
    assertThat(read(member, "SELECT status FROM public.privacy_request WHERE id = " + requestId))
        .isEqualTo("RECEIVED");
    assertThat(read(member, "SELECT count(*) FROM public.privacy_request_event")).isEqualTo("0");

    execute(
        operator,
        "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by)"
            + " VALUES ('boundary-verification', now(), now(), 'test')");
    for (Connection runtime : new Connection[] {member, operator}) {
      var failure =
          catchThrowableOfType(
              SQLException.class,
              () ->
                  execute(
                      runtime,
                      """
                      INSERT INTO public.billing_launch_trial_entitlement
                          (office_id, quote_id, seat_revision, grant_id, subscription_id,
                           starts_at, ends_at, activated_at)
                      VALUES (0, gen_random_uuid(), 0, 0, 0, now(), now() + interval '1 day', now())
                      """));
      assertThat(failure.getSQLState()).isEqualTo("23514");
      assertThat(failure.getMessage()).contains("launch trial entitlement does not match");
    }
  }

  private static Connection connect(PostgreSQLContainer postgres, String role, String password)
      throws SQLException {
    return DriverManager.getConnection(postgres.getJdbcUrl(), role, password);
  }

  private static void denied(Connection connection, String sql) {
    var failure = catchThrowableOfType(SQLException.class, () -> execute(connection, sql));
    assertNotNull(failure, sql);
    assertThat(failure.getSQLState()).as(sql).isEqualTo("42501");
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static String read(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      assertThat(rows.next()).isTrue();
      return rows.getString(1);
    }
  }
}
