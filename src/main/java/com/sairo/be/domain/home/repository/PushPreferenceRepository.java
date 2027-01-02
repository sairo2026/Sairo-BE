package com.sairo.be.domain.home.repository;

import com.sairo.be.domain.home.entity.PushCategory;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PushPreferenceRepository {

  private final JdbcClient jdbcClient;

  public PushPreferenceRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Map<PushCategory, Boolean> optionalCategories(long userId) {
    Map<PushCategory, Boolean> enabled = new EnumMap<>(PushCategory.class);
    PushCategory.optional().forEach(category -> enabled.put(category, true));
    jdbcClient
        .sql("SELECT category, enabled FROM app_user_push_preference WHERE user_id = :user")
        .param("user", userId)
        .query(
            rs -> {
              String name = rs.getString("category");
              boolean on = rs.getBoolean("enabled");
              PushCategory.optional().stream()
                  .filter(category -> category.name().equals(name))
                  .forEach(category -> enabled.put(category, on));
            });
    return enabled;
  }

  public void save(long userId, PushCategory category, boolean enabled, Instant now) {
    jdbcClient
        .sql(
            """
            INSERT INTO app_user_push_preference (user_id, category, enabled, updated_at)
            VALUES (:user, :category, :enabled, :now)
            ON CONFLICT (user_id, category) DO UPDATE SET
              enabled = EXCLUDED.enabled, updated_at = EXCLUDED.updated_at
            """)
        .param("user", userId)
        .param("category", category.name())
        .param("enabled", enabled)
        .param("now", Timestamp.from(now))
        .update();
  }
}
