package com.sairo.be.global.support;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class NotificationFeed {

  public record Window(Instant activeSince, boolean started) {}

  private static final Duration KEPT = Duration.ofDays(30);

  private final JdbcClient jdbcClient;

  public NotificationFeed(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Window enter(String name, Instant at, Duration longestGap) {
    Instant now = at.truncatedTo(ChronoUnit.MICROS);
    Instant since =
        jdbcClient
            .sql(
                """
                INSERT INTO notification_feed_state AS f (name, active_since, last_run_at)
                VALUES (:name, :now, :now)
                ON CONFLICT (name) DO UPDATE SET
                  active_since = CASE WHEN f.last_run_at < :oldest THEN :now ELSE f.active_since END,
                  last_run_at = GREATEST(f.last_run_at, :now)
                RETURNING active_since
                """)
            .param("name", name)
            .param("now", Timestamp.from(now))
            .param("oldest", Timestamp.from(now.minus(longestGap)))
            .query(Timestamp.class)
            .single()
            .toInstant();
    return new Window(since, since.equals(now));
  }

  public int forgetOld(Instant now) {
    return forgetBefore(now.minus(KEPT));
  }

  public boolean once(String eventKey, Instant now) {
    return jdbcClient
            .sql(
                "INSERT INTO notification_event (event_key, created_at) VALUES (:key, :now)"
                    + " ON CONFLICT (event_key) DO NOTHING")
            .param("key", eventKey)
            .param("now", Timestamp.from(now))
            .update()
        == 1;
  }

  public int forgetBefore(Instant before) {
    return jdbcClient
        .sql("DELETE FROM notification_event WHERE created_at < :before")
        .param("before", Timestamp.from(before))
        .update();
  }
}
