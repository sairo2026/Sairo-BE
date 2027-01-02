package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class DemandMatchMigrationIntegrationTest extends CustomerIntegrationTestBase {

  private static final List<String> INDEXES =
      List.of(
          "ix_property_photo_property_order",
          "ix_customer_demand_condition_office_recent",
          "ix_customer_demand_region_condition",
          "ix_property_office_listed_updated",
          "ix_property_office_name_active",
          "ix_property_office_name_archived",
          "ix_property_office_building_key",
          "ix_customer_consultation_revision_consultation");

  @Autowired private PlatformTransactionManager transactions;

  private static List<String> indexSteps() throws IOException {
    return List.of(
        indexStep("V133__index_property_photo_order.sql"),
        indexStep("V134__match_demand_with_property.sql"),
        indexStep("V136__index_property_name_list.sql"),
        indexStep("V138__index_consultation_revision_parent.sql"));
  }

  private static String indexStep(String file) throws IOException {
    String sql =
        new ClassPathResource("db/migration/" + file).getContentAsString(StandardCharsets.UTF_8);
    return sql.substring(sql.indexOf("DO $$"));
  }

  private static String verification(int version) throws IOException {
    return Files.readString(Path.of("deploy", "db-runtime", "verify-v" + version + ".sql"));
  }

  private String constraint(String relation, String name) {
    return jdbcTemplate.queryForObject(
        "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = to_regclass(?)"
            + " AND conname = ?",
        String.class,
        relation,
        name);
  }

  private void rolledBack(Runnable work) {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              work.run();
            });
  }

  private long built() {
    return INDEXES.stream()
        .filter(
            name ->
                Boolean.TRUE.equals(
                    jdbcTemplate.queryForObject(
                        "SELECT to_regclass('public.' || ?) IS NOT NULL", Boolean.class, name)))
        .count();
  }

  @Test
  void 큰_표의_검사_조건은_검증하지_않고_더하며_나중에_따로_검증한다() {
    String states =
        "SELECT string_agg(convalidated::text, ',') FROM pg_constraint WHERE conname IN"
            + " ('ck_customer_demand_condition_end', 'ck_property_area_source')";
    assertThat(jdbcTemplate.queryForObject(states, String.class)).isEqualTo("false,false");
    rolledBack(
        () -> {
          jdbcTemplate.execute(
              "ALTER TABLE public.customer_demand_condition"
                  + " VALIDATE CONSTRAINT ck_customer_demand_condition_end");
          jdbcTemplate.execute(
              "ALTER TABLE public.property VALIDATE CONSTRAINT ck_property_area_source");
          assertThat(jdbcTemplate.queryForObject(states, String.class)).isEqualTo("true,true");
        });
  }

  @Test
  void 배포_검증이_비교하는_트리거와_제약_정의가_실제_정의와_같다() throws Exception {
    for (var target :
        Map.of(
                "customer_demand_condition_office",
                134,
                "customer_demand_condition_deleted_role_relation",
                137)
            .entrySet()) {
      String definition =
          jdbcTemplate.queryForObject(
              "SELECT pg_get_triggerdef(oid) FROM pg_trigger WHERE tgname = ?",
              String.class,
              target.getKey());
      assertThat(verification(target.getValue()).replaceAll("'\\s*\\|\\|\\s*'", ""))
          .contains(
              "'" + definition.replace("EXECUTE FUNCTION public.", "EXECUTE FUNCTION ") + "'");
    }
    String verification = verification(137);
    for (var target :
        Map.of(
                "ck_customer_demand_condition_end",
                "public.customer_demand_condition",
                "ck_property_area_source",
                "public.property")
            .entrySet()) {
      String name = target.getKey();
      String relation = target.getValue();
      rolledBack(
          () -> {
            jdbcTemplate.execute("ALTER TABLE " + relation + " VALIDATE CONSTRAINT " + name);
            String definition = constraint(relation, name);
            assertThat(verification).contains("$d$" + definition + "$d$");
            jdbcTemplate.execute(
                "ALTER TABLE "
                    + relation
                    + " DROP CONSTRAINT "
                    + name
                    + ", ADD CONSTRAINT "
                    + name
                    + " "
                    + definition);
            assertThat(verification).contains("$d$" + constraint(relation, name) + "$d$");
          });
    }
  }

  @Test
  void 다시_실행해도_그대로이고_미루면_건너뛰며_다른_정의의_색인은_거부한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long customer = createCustomer(cookieOf(owner), "희망", null, owner.membership().getId());
    List<String> steps = indexSteps();
    rolledBack(
        () -> {
          jdbcTemplate.update(
              "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
              customer);
          jdbcTemplate.update("UPDATE customer_demand_condition SET office_id = NULL");
          steps.forEach(jdbcTemplate::execute);
          assertThat(built()).isEqualTo(INDEXES.size());
          assertThat(
                  jdbcTemplate.queryForObject(
                      "SELECT office_id FROM customer_demand_condition WHERE customer_id = ?",
                      Long.class,
                      customer))
              .isEqualTo(owner.office().getId());
        });
    rolledBack(
        () -> {
          INDEXES.forEach(name -> jdbcTemplate.execute("DROP INDEX public." + name));
          jdbcTemplate.execute("SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on'");
          steps.forEach(jdbcTemplate::execute);
          assertThat(built()).isZero();
          jdbcTemplate.execute("SET LOCAL sairo.defer_customer_phone_pair_backfill = 'off'");
          steps.forEach(jdbcTemplate::execute);
          assertThat(built()).isEqualTo(INDEXES.size());
        });
    rolledBack(
        () -> {
          jdbcTemplate.execute("DROP INDEX public.ix_property_office_listed_updated");
          jdbcTemplate.execute(
              "CREATE INDEX ix_property_office_listed_updated ON public.property (office_id)");
          assertThatThrownBy(() -> jdbcTemplate.execute(steps.get(1)))
              .isInstanceOf(DataAccessException.class)
              .hasMessageContaining("ix_property_office_listed_updated");
        });
    rolledBack(
        () -> {
          jdbcTemplate.execute("DROP INDEX public.ix_property_office_building_key");
          jdbcTemplate.execute(
              "CREATE INDEX ix_property_office_building_key ON public.property (office_id)");
          assertThatThrownBy(() -> jdbcTemplate.execute(steps.get(2)))
              .isInstanceOf(DataAccessException.class)
              .hasMessageContaining("ix_property_office_building_key");
        });
    rolledBack(
        () -> {
          jdbcTemplate.execute("DROP INDEX public.ix_customer_consultation_revision_consultation");
          jdbcTemplate.execute(
              "CREATE INDEX ix_customer_consultation_revision_consultation"
                  + " ON public.customer_consultation_revision (consultation_id DESC)");
          assertThatThrownBy(() -> jdbcTemplate.execute(steps.get(3)))
              .isInstanceOf(DataAccessException.class)
              .hasMessageContaining("ix_customer_consultation_revision_consultation");
        });
  }
}
