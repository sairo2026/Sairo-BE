package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class V167ResubscriptionUpgradeTest {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final String MIGRATOR = "boundary_migrator";
  private static final String PASSWORD = UUID.randomUUID().toString();

  private static final String FUNCTIONS =
      """
      SELECT string_agg(pg_get_functiondef(p.oid) || coalesce(p.proacl::text, ''), E'\n'
                        ORDER BY p.oid::regprocedure::text)
        FROM pg_proc p
       WHERE p.pronamespace = 'public'::regnamespace AND p.prokind = 'f'
      """;

  private static final String RELATIONS =
      """
      SELECT string_agg(line, E'\n' ORDER BY line)
        FROM (SELECT c.relname || ' ' || c.relkind::text || ' ' || coalesce(c.relacl::text, '') AS line
                FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace
              UNION ALL
              SELECT a.attrelid::regclass::text || ' ' || a.attname || ' '
                     || format_type(a.atttypid, a.atttypmod) || ' ' || a.attnotnull
                FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid
               WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r'
                 AND a.attnum > 0 AND NOT a.attisdropped
              UNION ALL
              SELECT k.conrelid::regclass::text || ' ' || k.conname || ' ' || pg_get_constraintdef(k.oid)
                FROM pg_constraint k WHERE k.connamespace = 'public'::regnamespace
              UNION ALL
              SELECT pg_get_triggerdef(t.oid) || ' ' || t.tgenabled::text
                FROM pg_trigger t WHERE NOT t.tgisinternal) lines
      """;

  private static final Map<String, String> EARLIER_IMAGE_QUERIES = new LinkedHashMap<>();

  static {
    EARLIER_IMAGE_QUERIES.put(
        "terms",
        """
        SELECT id, kind, plan_code, price_revision, member_limit, monthly_amount_won,
               vat_amount_won, vat_rate_bp, terms_version
          FROM billing_flat_rate_contract
         WHERE office_id = %1$d AND NOT billing_launch_paid_promotion_withdrawn(id)
           AND NOT billing_launch_paid_promotion_refund_closed(id)
         ORDER BY (kind = 'LAUNCH_TRIAL_CONTINUATION') DESC, id LIMIT 1
        """);
    EARLIER_IMAGE_QUERIES.put(
        "stored",
        """
        SELECT c.id, c.kind, c.status, c.member_limit,
               billing_flat_rate_contract_charge_not_before(c.office_id) AS charge_not_before
          FROM billing_flat_rate_contract c
         WHERE c.office_id = %1$d
           AND c.kind IN ('LAUNCH_TRIAL_CONTINUATION', 'GENERAL_FIRST_PAID')
           AND (c.kind = 'LAUNCH_TRIAL_CONTINUATION' OR EXISTS (
               SELECT FROM billing_launch_promotion_enrollment e
                WHERE e.office_id = c.office_id AND e.status = 'INELIGIBLE' AND e.offer = 'NONE'))
        """);
    EARLIER_IMAGE_QUERIES.put(
        "charge open",
        """
        SELECT EXISTS (
            SELECT 1 FROM billing_flat_rate_contract c
             WHERE c.office_id = %1$d
               AND NOT billing_launch_paid_promotion_withdrawn(c.id)
               AND NOT billing_launch_paid_promotion_refund_closed(c.id)
               AND (c.kind = 'LAUNCH_TRIAL_CONTINUATION'
                    OR (c.kind = 'GENERAL_FIRST_PAID'
                        AND billing_general_first_paid_open(c.office_id))
                    OR (c.kind = 'LAUNCH_PAID_PROMOTION'
                        AND billing_launch_paid_promotion_open(c.office_id)))) AS open
        """);
    EARLIER_IMAGE_QUERIES.put(
        "judgements",
        """
        SELECT billing_flat_rate_contract_charge_not_before(%1$d) AS charge_not_before,
               billing_general_first_paid_open(%1$d) AS general_open,
               billing_launch_paid_promotion_open(%1$d) AS promotion_open,
               billing_launch_paid_promotion_office_eligible(%1$d, true, '2027-01-10') AS eligible
        """);
    EARLIER_IMAGE_QUERIES.put("one seat", "SELECT billing_validate_office_seats(%1$d, 1)");
    EARLIER_IMAGE_QUERIES.put("four seats", "SELECT billing_validate_office_seats(%1$d, 4)");
  }

  private static final Map<String, String> EARLIER_IMAGE_WRITES = new LinkedHashMap<>();

  static {
    EARLIER_IMAGE_WRITES.put(
        "contract",
        """
        INSERT INTO billing_flat_rate_contract (id, office_id, kind, quote_id,
            confirmed_by_membership_id, confirmed_by_user_id, plan_code, price_revision,
            member_limit, occupied_seats, monthly_amount_won, vat_amount_won, vat_rate_bp,
            terms_code, terms_version, terms_content_hash, statement_version, statement_text,
            statement_hash, confirmed_at, status)
        VALUES (gen_random_uuid(), %1$d, 'GENERAL_FIRST_PAID', gen_random_uuid(), %1$d, %1$d,
            'PERSONAL', 1, 1, 1, 39000, 3545, 1000, 'SUBSCRIPTION_PURCHASE', '1.1',
            repeat('a', 64), 'FLAT_RATE_CONTRACT_V2', 'x',
            encode(sha256(convert_to('x', 'UTF8')), 'hex'), '2027-01-10',
            'AWAITING_PAID_ELIGIBILITY_APPROVAL')
        """);
    EARLIER_IMAGE_WRITES.put(
        "purchase consent",
        "INSERT INTO subscription_purchase_consent (subscription_id, agreed) VALUES (%1$d, true)");
    EARLIER_IMAGE_WRITES.put(
        "paid consent",
        """
        INSERT INTO billing_flat_rate_paid_consent (id, contract_id, office_id, subscription_id,
            consented_by_membership_id, consented_by_user_id, terms_agreement_id,
            purchase_consent_id, billing_key_environment, statement_version, statement_text,
            statement_hash, charge_not_before, recorded_at)
        SELECT gen_random_uuid(), c.id, %1$d, %1$d, %1$d, %1$d, %1$d, %1$d, 'LIVE',
               'FLAT_RATE_PAID_CONVERSION_V2', 'x',
               encode(sha256(convert_to('x', 'UTF8')), 'hex'), c.confirmed_at, '2027-01-10'
          FROM billing_flat_rate_contract c WHERE c.office_id = %1$d
         ORDER BY c.id LIMIT 1
        """);
  }

  @Container
  private final PostgreSQLContainer postgres =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
          .withDatabaseName("boundary_test");

  @Test
  void anEarlierImageSeesNoDifferenceBeforeTheRuntimeGrantsAreAppliedAgain() throws Exception {
    try (var admin = connect(postgres.getUsername(), postgres.getPassword())) {
      for (String role : List.of(MEMBER, OPERATOR, MIGRATOR)) {
        execute(admin, "CREATE ROLE " + role + " LOGIN NOINHERIT PASSWORD '" + PASSWORD + "'");
      }
      execute(admin, "ALTER DATABASE " + postgres.getDatabaseName() + " OWNER TO " + MIGRATOR);
      execute(
          admin, "REVOKE CREATE, TEMP ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
      flyway("166?").migrate();
      try (var migrator = connect(MIGRATOR, PASSWORD)) {
        for (String script :
            List.of("v52", "trusted-devices", "v54-v56", "v57", "v61", "v70", "v87", "v125")) {
          apply(migrator, script);
        }
      }
      seed(admin);
    }

    try (var member = connect(MEMBER, PASSWORD);
        var operator = connect(OPERATOR, PASSWORD);
        var migrator = connect(MIGRATOR, PASSWORD)) {
      List<String> memberBefore = observe(member, true);
      List<String> operatorBefore = observe(operator, false);
      assertThat(memberBefore)
          .anyMatch(line -> line.startsWith("terms 1: (") && line.contains("GENERAL_FIRST_PAID"))
          .anyMatch(line -> line.startsWith("terms 2: (") && line.contains("LAUNCH_PAID_PROMOTION"))
          .contains("terms 3: null", "charge open 1: (t)", "charge open 2: (t)")
          .anyMatch(line -> line.startsWith("four seats 1: 23P50"))
          .anyMatch(line -> line.startsWith("contract 1: 23514"))
          .anyMatch(line -> line.startsWith("paid consent 1: 23514"))
          .noneMatch(line -> line.contains("42501"));
      assertThat(operatorBefore).noneMatch(line -> line.contains("42501"));

      flyway("latest").migrate();

      assertThat(observe(member, true)).isEqualTo(memberBefore);
      assertThat(observe(operator, false)).isEqualTo(operatorBefore);
      assertThat(verified(migrator)).isTrue();
      apply(migrator, "v167");
      assertThat(verified(migrator)).isTrue();
      assertThat(read(member, "SELECT count(*) FROM billing_flat_rate_contract_closure"))
          .isEqualTo("0");
      for (Connection runtime : List.of(member, operator)) {
        assertThat(attempt(runtime, "DELETE FROM billing_flat_rate_contract_closure"))
            .startsWith("42501");
        assertThat(
                attempt(runtime, "UPDATE billing_flat_rate_contract_closure SET closed_at = now()"))
            .startsWith("42501");
      }
      assertThat(
              attempt(
                  operator,
                  "INSERT INTO billing_flat_rate_contract_closure (contract_id)"
                      + " VALUES (gen_random_uuid())"))
          .startsWith("42501");
    }
  }

  @Test
  void theReversalRestoresEveryReplacedDefinitionAndRefusesOnceAContractWasRenewed()
      throws Exception {
    try (var admin = connect(postgres.getUsername(), postgres.getPassword())) {
      execute(admin, "CREATE ROLE " + MIGRATOR + " LOGIN NOINHERIT PASSWORD '" + PASSWORD + "'");
      execute(admin, "ALTER DATABASE " + postgres.getDatabaseName() + " OWNER TO " + MIGRATOR);
      flyway("166?").migrate();
      String functions = read(admin, FUNCTIONS);
      String relations = read(admin, RELATIONS);
      flyway("latest").migrate();
      assertThat(read(admin, FUNCTIONS)).isNotEqualTo(functions);
      assertThat(read(admin, RELATIONS)).isNotEqualTo(relations);

      String reversal = Files.readString(Path.of("deploy/db-runtime/rollback-v167.sql"));
      try (var migrator = connect(MIGRATOR, PASSWORD)) {
        execute(admin, "SET session_replication_role = replica");
        general(admin, 1);
        for (String renewed :
            List.of(
                "UPDATE billing_flat_rate_contract SET contract_round = 2",
                "INSERT INTO billing_flat_rate_contract_closure (contract_id, office_id,"
                    + " subscription_id, subscription_ended_at, closed_by_membership_id)"
                    + " SELECT id, 1, 1, '2027-01-05', 1 FROM billing_flat_rate_contract")) {
          execute(admin, renewed);
          assertThat(attempt(migrator, reversal)).startsWith("P0001").contains("preserve");
          execute(migrator, "ROLLBACK");
          execute(admin, "UPDATE billing_flat_rate_contract SET contract_round = 1");
          execute(admin, "DELETE FROM billing_flat_rate_contract_closure");
        }
        execute(admin, "SET session_replication_role = origin");

        execute(migrator, reversal);
      }

      assertThat(read(admin, FUNCTIONS)).isEqualTo(functions);
      assertThat(read(admin, RELATIONS)).isEqualTo(relations);
      assertThat(read(admin, "SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo("1");
    }
  }

  private static void seed(Connection admin) throws SQLException {
    execute(admin, "SET session_replication_role = replica");
    for (int office = 1; office <= 5; office++) {
      execute(
          admin,
          """
          INSERT INTO app_user (id, name, kakao_provider_key) VALUES (%1$d, '합성', 'v167-%1$d');
          INSERT INTO office (id, name, entity_type, registration_authority,
              real_estate_license_number, business_registration_number, representative_name,
              representative_phone, address)
          VALUES (%1$d, '합성', 'INDIVIDUAL', '합성', 'V167-%1$d', '0000000000', '합성',
              '00000000000', '합성');
          INSERT INTO office_membership (id, office_id, user_id, role, status)
          VALUES (%1$d, %1$d, %1$d, 'OWNER', 'APPROVED');
          INSERT INTO billing_launch_promotion_enrollment (office_id, registration_authority,
              real_estate_license_number, policy_version, offer, initial_offer, reason, status,
              joined_at, free_months)
          VALUES (%1$d, '합성', 'V167-%1$d', 'DEC_2026_V1', 'NONE', 'NONE',
              'OUTSIDE_GENERAL_WINDOW', 'INELIGIBLE', '2027-01-01', 0)
          """
              .formatted(office));
    }
    subscription(admin, 1, "'ENDED'", "'2027-01-05'");
    subscription(admin, 2, "'ACTIVE'", "NULL");
    subscription(admin, 3, "'ENDED'", "'2027-01-05'");
    subscription(admin, 4, "'PRE_PAYMENT'", "NULL");
    subscription(admin, 5, "'PRE_PAYMENT'", "NULL");
    general(admin, 1);
    promotion(admin, 2);
    promotion(admin, 3);
    promotion(admin, 4);
    general(admin, 4);
    for (int office = 1; office <= 3; office++) {
      invoice(admin, office);
    }
    for (int office = 2; office <= 3; office++) {
      execute(
          admin,
          """
          INSERT INTO billing_launch_paid_promotion_benefit (contract_id, office_id,
              subscription_id, first_invoice_id, normal_monthly_amount_won,
              first_payment_amount_won, discount_amount_won, free_months,
              free_benefit_amount_won, paid_period_starts_at, paid_period_ends_at,
              free_period_ends_at, recorded_at)
          SELECT id, office_id, office_id, office_id, 39000, 19500, 19500, 1, 39000,
                 '2027-01-01', '2027-02-01', '2027-03-01', '2027-01-01'
            FROM billing_flat_rate_contract WHERE office_id = %d
          """
              .formatted(office));
    }
    execute(
        admin,
        """
        INSERT INTO billing_launch_paid_promotion_refund_closure (contract_id, office_id,
            subscription_id, first_invoice_id, refund_request_id, reason_code, basis)
        SELECT id, 3, 3, 3, 3, 'REFUND_FULL_FIRST_PAYMENT', 'OWNER_REFUND_REQUEST'
          FROM billing_flat_rate_contract WHERE office_id = 3;
        INSERT INTO billing_launch_paid_promotion_withdrawal (contract_id, office_id, reason,
            withdrawn_by_membership_id, withdrawn_by_user_id)
        SELECT id, 4, 'OWNER_REQUEST', 4, 4
          FROM billing_flat_rate_contract WHERE office_id = 4 AND kind = 'LAUNCH_PAID_PROMOTION'
        """);
    execute(admin, "SET session_replication_role = origin");
  }

  private static void subscription(Connection admin, int office, String status, String endedAt)
      throws SQLException {
    execute(
        admin,
        "INSERT INTO subscription (id, office_id, plan, status, ended_at) VALUES (%1$d, %1$d,"
                .formatted(office)
            + " 'SOLO', "
            + status
            + ", "
            + endedAt
            + ")");
  }

  private static void invoice(Connection admin, int office) throws SQLException {
    execute(
        admin,
        """
        INSERT INTO billing_invoice (id, office_id, invoice_kind, subscription_id,
            billing_period_start, billing_period_end, amount, member_count_snapshot,
            unit_price_snapshot, vat_included_amount, price_version, consent_version,
            consent_amount_limit, consented_at, purchase_consent_id, status, due_at, paid_at,
            supply_amount, vat_amount, vat_rate_bp_snapshot)
        VALUES (%1$d, %1$d, 'SUBSCRIPTION', %1$d, '2027-01-01', '2027-02-01', 39000, 1, 39000,
            39000, 'FLAT', '1.1', 39000, '2027-01-01', %1$d, 'PAID', '2027-01-01',
            '2027-01-01', 35455, 3545, 1000)
        """
            .formatted(office));
  }

  private static void general(Connection admin, int office) throws SQLException {
    execute(
        admin,
        """
        INSERT INTO billing_flat_rate_contract (id, office_id, kind, quote_id,
            confirmed_by_membership_id, confirmed_by_user_id, plan_code, price_revision,
            member_limit, occupied_seats, monthly_amount_won, vat_amount_won, vat_rate_bp,
            terms_code, terms_version, terms_content_hash, statement_version, statement_text,
            statement_hash, confirmed_at, status)
        VALUES ('00000000-0000-0000-0000-0000000001%1$02d', %1$d, 'GENERAL_FIRST_PAID',
            gen_random_uuid(), %1$d, %1$d, 'PERSONAL', 1, 1, 1, 39000, 3545, 1000,
            'SUBSCRIPTION_PURCHASE', '1.1', repeat('a', 64), 'FLAT_RATE_CONTRACT_V2', 'x',
            encode(sha256(convert_to('x', 'UTF8')), 'hex'), '2027-01-01',
            'AWAITING_PAID_ELIGIBILITY_APPROVAL')
        """
            .formatted(office));
  }

  private static void promotion(Connection admin, int office) throws SQLException {
    execute(
        admin,
        """
        INSERT INTO billing_flat_rate_contract (id, office_id, kind, quote_id,
            confirmed_by_membership_id, confirmed_by_user_id, plan_code, price_revision,
            member_limit, occupied_seats, monthly_amount_won, vat_amount_won, vat_rate_bp,
            terms_code, terms_version, terms_content_hash, statement_version, statement_text,
            statement_hash, confirmed_at, status, promotion_policy_revision_id,
            promotion_discount_percent, promotion_first_amount_won,
            promotion_first_vat_amount_won, promotion_free_months)
        VALUES ('00000000-0000-0000-0000-0000000002%1$02d', %1$d, 'LAUNCH_PAID_PROMOTION',
            gen_random_uuid(), %1$d, %1$d, 'PERSONAL', 1, 1, 1, 39000, 3545, 1000,
            'SUBSCRIPTION_PURCHASE', '1.1', repeat('a', 64), 'LAUNCH_PAID_PROMOTION_CONTRACT_V1',
            'x', encode(sha256(convert_to('x', 'UTF8')), 'hex'), '2027-01-01',
            'AWAITING_PROMOTION_FIRST_PAYMENT', 1, 50, 19500, 1773, 1)
        """
            .formatted(office));
  }

  private static List<String> observe(Connection runtime, boolean writes) {
    List<String> seen = new ArrayList<>();
    for (int office = 1; office <= 5; office++) {
      int target = office;
      EARLIER_IMAGE_QUERIES.forEach(
          (label, query) ->
              seen.add(
                  label
                      + " "
                      + target
                      + ": "
                      + attempt(
                          runtime,
                          "SELECT string_agg(t::text, '|' ORDER BY t::text) FROM ("
                              + query.formatted(target)
                              + ") t")));
      if (writes) {
        EARLIER_IMAGE_WRITES.forEach(
            (label, query) ->
                seen.add(label + " " + target + ": " + attempt(runtime, query.formatted(target))));
      }
    }
    return seen;
  }

  private static String attempt(Connection connection, String sql) {
    try (var statement = connection.createStatement()) {
      if (!statement.execute(sql)) {
        return "updated " + statement.getUpdateCount();
      }
      try (var rows = statement.getResultSet()) {
        return rows.next() ? String.valueOf(rows.getString(1)) : "none";
      }
    } catch (SQLException e) {
      return e.getSQLState() + " " + e.getMessage().lines().findFirst().orElse("");
    }
  }

  private static boolean verified(Connection migrator) throws Exception {
    String sql = Files.readString(Path.of("deploy/db-runtime/verify-v167.sql"));
    return "t".equals(read(migrator, sql.substring(sql.indexOf("SELECT EXISTS"))));
  }

  private static void apply(Connection migrator, String script) throws Exception {
    execute(migrator, Files.readString(Path.of("deploy/db-runtime/apply-" + script + ".sql")));
  }

  private Flyway flyway(String target) {
    return Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), MIGRATOR, PASSWORD)
        .locations("filesystem:src/main/resources/db/migration")
        .target(target)
        .load();
  }

  private Connection connect(String user, String password) throws SQLException {
    return DriverManager.getConnection(postgres.getJdbcUrl(), user, password);
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static String read(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getString(1);
    }
  }
}
