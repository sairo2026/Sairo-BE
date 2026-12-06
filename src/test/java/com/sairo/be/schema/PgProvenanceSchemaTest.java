package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

class PgProvenanceSchemaTest extends AbstractPostgresSchemaTest {

  private static void execute(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static String queryString(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getString(1);
    }
  }

  private long legacyCustomer(Connection conn) throws SQLException {
    long office = insertOffice(conn, "출처 시험 사무소", uniqueBizNo());
    execute(
        conn,
        "INSERT INTO billing_customer (office_id, toss_customer_key, billing_key_encrypted)"
            + " VALUES ("
            + office
            + ", 'legacy-customer-"
            + office
            + "', 'enc-legacy')");
    return office;
  }

  private void assertImmutable(ConnectionAction action) {
    assertThatThrownBy(() -> withRollback(action))
        .isInstanceOf(SQLException.class)
        .extracting(e -> ((SQLException) e).getSQLState())
        .isEqualTo("55000");
  }

  @Test
  void 기존_빌링키는_UNKNOWN으로_남고_같은_키로는_TEST로_다시_분류할_수_없다() throws SQLException {
    withRollback(
        conn -> {
          long office = legacyCustomer(conn);
          assertThat(
                  queryString(
                      conn,
                      "SELECT billing_key_pg_environment FROM billing_customer WHERE office_id = "
                          + office))
              .isEqualTo("UNKNOWN");
        });
    assertImmutable(
        conn -> {
          long office = legacyCustomer(conn);
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_pg_environment = 'TEST',"
                  + " billing_key_pg_credential_ref = 'ref' WHERE office_id = "
                  + office);
        });
  }

  @Test
  void 새_키로_교체할_때만_출처가_바뀌고_새_키는_출처를_알아야_한다() throws SQLException {
    withRollback(
        conn -> {
          long office = legacyCustomer(conn);
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_encrypted = 'enc-new',"
                  + " billing_key_pg_environment = 'TEST', billing_key_pg_credential_ref = 'ref'"
                  + " WHERE office_id = "
                  + office);
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_encrypted = NULL,"
                  + " billing_key_pg_environment = 'UNKNOWN', billing_key_pg_credential_ref = NULL"
                  + " WHERE office_id = "
                  + office);
        });
    assertImmutable(
        conn -> {
          long office = legacyCustomer(conn);
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_encrypted = 'enc-new',"
                  + " billing_key_pg_environment = 'TEST', billing_key_pg_credential_ref = 'ref'"
                  + " WHERE office_id = "
                  + office);
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_encrypted = 'enc-newer',"
                  + " billing_key_pg_environment = 'UNKNOWN', billing_key_pg_credential_ref = NULL"
                  + " WHERE office_id = "
                  + office);
        });
  }

  @Test
  void 출처를_모르는_키_행도_키를_그대로_둔_변경과_키_삭제는_할_수_있다() throws SQLException {
    withRollback(
        conn -> {
          long office = legacyCustomer(conn);
          execute(
              conn, "UPDATE billing_customer SET card_last4 = '9999' WHERE office_id = " + office);
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_encrypted = NULL WHERE office_id = "
                  + office);
          assertThat(
                  queryString(
                      conn,
                      "SELECT billing_key_pg_environment FROM billing_customer WHERE office_id = "
                          + office))
              .isEqualTo("UNKNOWN");
        });
  }

  @Test
  void 출처를_모르는_채로_새_키를_넣거나_기존_키를_바꿀_수_없다() {
    assertImmutable(
        conn -> {
          long office = legacyCustomer(conn);
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_encrypted = 'enc-replaced'"
                  + " WHERE office_id = "
                  + office);
        });
    assertImmutable(
        conn -> {
          long office = insertOffice(conn, "키 없는 사무소", uniqueBizNo());
          execute(
              conn,
              "INSERT INTO billing_customer (office_id, toss_customer_key) VALUES ("
                  + office
                  + ", 'keyless-customer-"
                  + office
                  + "')");
          execute(
              conn,
              "UPDATE billing_customer SET billing_key_encrypted = 'enc-first'"
                  + " WHERE office_id = "
                  + office);
        });
  }

  @Test
  void LIVE_출처는_상점과_지문이_없으면_저장하지_않는다() {
    assertConstraintViolation(
        "23514",
        "ck_billing_customer_pg_provenance",
        conn -> {
          long office = insertOffice(conn, "LIVE 시험 사무소", uniqueBizNo());
          execute(
              conn,
              "INSERT INTO billing_customer (office_id, toss_customer_key, billing_key_encrypted,"
                  + " billing_key_pg_environment, billing_key_pg_credential_ref) VALUES ("
                  + office
                  + ", 'live-customer-"
                  + office
                  + "', 'enc-live', 'LIVE', 'ref')");
        });
  }

  @Test
  void 폐기_대기열의_출처는_바꿀_수_없다() {
    assertImmutable(
        conn -> {
          long office = insertOffice(conn, "폐기 시험 사무소", uniqueBizNo());
          execute(
              conn,
              "INSERT INTO billing_pending_key_deletion (office_id, encrypted_key) VALUES ("
                  + office
                  + ", 'enc-legacy')");
          execute(
              conn,
              "UPDATE billing_pending_key_deletion SET pg_environment = 'TEST',"
                  + " pg_credential_ref = 'ref' WHERE office_id = "
                  + office);
        });
  }
}
