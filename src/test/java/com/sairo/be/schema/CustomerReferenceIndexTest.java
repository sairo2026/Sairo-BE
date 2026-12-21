package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CustomerReferenceIndexTest extends AbstractPostgresSchemaTest {

  @Test
  void 고객을_참조하는_모든_외래키는_그_열로_시작하는_색인을_가진다() throws Exception {
    List<String> missing = new ArrayList<>();
    try (Connection conn = connect();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                """
                SELECT c.conrelid::regclass::text || '.' || c.conname
                FROM pg_constraint c
                JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
                WHERE c.contype = 'f' AND c.confrelid = 'public.customer'::regclass
                  AND NOT EXISTS (
                    SELECT 1 FROM pg_index i
                    WHERE i.indrelid = c.conrelid AND i.indisvalid
                      AND (i.indpred IS NULL
                        OR pg_get_expr(i.indpred, i.indrelid)
                          = '(' || quote_ident(a.attname) || ' IS NOT NULL)')
                      AND (i.indkey[0] = c.conkey[1]
                        OR (SELECT array_agg(k ORDER BY k)
                            FROM unnest((i.indkey::int2[])[0:cardinality(c.conkey) - 1]) k)
                          = (SELECT array_agg(k ORDER BY k) FROM unnest(c.conkey) k)))
                ORDER BY 1
                """)) {
      while (rs.next()) {
        missing.add(rs.getString(1));
      }
    }
    assertThat(missing).isEmpty();
  }

  @Test
  void 고객_상세와_반입_취소의_연결_확인은_표_전체를_읽지_않는다() throws Exception {
    List<String> lookups =
        List.of(
            "SELECT EXISTS (SELECT 1 FROM customer_consultation WHERE customer_id IN (1, 2))",
            "SELECT EXISTS (SELECT 1 FROM visit_coordination WHERE customer_id IN (1, 2))",
            "SELECT EXISTS (SELECT 1 FROM contract_party WHERE customer_id IN (1, 2))",
            "SELECT EXISTS (SELECT 1 FROM task WHERE related_customer_id IN (1, 2))",
            "SELECT cc.id FROM customer_consultation cc WHERE cc.customer_id IN (1, 2)"
                + " ORDER BY cc.occurred_at DESC, cc.id DESC",
            "SELECT id FROM task WHERE related_customer_id IN (1, 2) AND office_id = 1"
                + " AND status <> 'CANCELLED' ORDER BY due_date, id");
    withRollback(
        conn -> {
          try (Statement statement = conn.createStatement()) {
            statement.execute("SET LOCAL enable_seqscan = off");
            for (String lookup : lookups) {
              StringBuilder plan = new StringBuilder();
              try (ResultSet rs = statement.executeQuery("EXPLAIN " + lookup)) {
                while (rs.next()) {
                  plan.append(rs.getString(1)).append('\n');
                }
              }
              assertThat(plan.toString()).as(lookup).doesNotContain("Seq Scan");
            }
          }
        });
  }
}
