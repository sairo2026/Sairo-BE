package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class V66FieldNameScopeTest extends AbstractPostgresSchemaTest {

  @Test
  void 서로_다른_사무소는_같은_시스템_카테고리에_같은_필드_이름을_가질_수_있다() throws Exception {
    withRollback(
        conn -> {
          long category = insertSystemCategory(conn);
          long officeA = insertOffice(conn, "사무소A", uniqueBizNo());
          long officeB = insertOffice(conn, "사무소B", uniqueBizNo());

          insertField(conn, category, officeA, "주차대수");
          insertField(conn, category, officeB, "주차대수");

          assertThat(countFields(conn, category, "주차대수")).isEqualTo(2);
        });
  }

  @Test
  void 같은_사무소는_같은_카테고리에_같은_필드_이름을_두_번_만들_수_없다() {
    assertConstraintViolation(
        "23505",
        "uq_property_custom_field_office_name",
        conn -> {
          long category = insertSystemCategory(conn);
          long office = insertOffice(conn, "사무소", uniqueBizNo());

          insertField(conn, category, office, "주차대수");
          insertField(conn, category, office, "주차대수");
        });
  }

  @Test
  void 시스템_정의는_같은_카테고리에_같은_필드_이름을_두_번_만들_수_없다() {
    assertConstraintViolation(
        "23505",
        "uq_property_custom_field_system_name",
        conn -> {
          long category = insertSystemCategory(conn);

          insertField(conn, category, null, "공시지가");
          insertField(conn, category, null, "공시지가");
        });
  }

  private long insertSystemCategory(Connection conn) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO property_category (office_id, code, name, is_system)"
                + " VALUES (NULL, ?, '시험 카테고리', true) RETURNING id")) {
      ps.setString(1, "T" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private void insertField(Connection conn, long categoryId, Long officeId, String name)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO property_custom_field_definition"
                + " (category_id, office_id, field_name, field_type) VALUES (?, ?, ?, 'TEXT')")) {
      ps.setLong(1, categoryId);
      if (officeId == null) {
        ps.setNull(2, java.sql.Types.BIGINT);
      } else {
        ps.setLong(2, officeId);
      }
      ps.setString(3, name);
      ps.executeUpdate();
    }
  }

  private int countFields(Connection conn, long categoryId, String name) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT count(*) FROM property_custom_field_definition"
                + " WHERE category_id = ? AND field_name = ?")) {
      ps.setLong(1, categoryId);
      ps.setString(2, name);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getInt(1);
      }
    }
  }
}
