package com.sairo.be.domain.ops.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class OperatorTrustedDeviceRepository {

  public record Device(
      UUID id,
      long operatorId,
      String label,
      String userAgentHash,
      Instant createdAt,
      Instant lastActiveAt,
      Instant expiresAt,
      Instant revokedAt) {}

  public record Token(UUID deviceId, long operatorId, boolean consumed) {}

  private final JdbcClient jdbc;

  public OperatorTrustedDeviceRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public void create(Device device) {
    jdbc.sql(
            """
        INSERT INTO operator_trusted_device
          (id, operator_account_id, label, user_agent_hash, created_at, last_active_at, expires_at)
          VALUES (:id, :owner, :label, :agent, :created, :created, :expires)
        """)
        .param("id", device.id())
        .param("owner", device.operatorId())
        .param("label", device.label())
        .param("agent", device.userAgentHash())
        .param("created", Timestamp.from(device.createdAt()))
        .param("expires", Timestamp.from(device.expiresAt()))
        .update();
  }

  public Optional<Token> token(String hash) {
    return jdbc.sql(
            """
        SELECT t.device_id, d.operator_account_id, t.consumed_at IS NOT NULL AS consumed
          FROM operator_trusted_refresh_token t JOIN operator_trusted_device d ON d.id = t.device_id
          WHERE t.token_hash = :hash
        """)
        .param("hash", hash)
        .query(
            (rs, row) ->
                new Token(
                    rs.getObject("device_id", UUID.class),
                    rs.getLong("operator_account_id"),
                    rs.getBoolean("consumed")))
        .optional();
  }

  public Optional<Device> lock(UUID id) {
    return jdbc.sql("SELECT * FROM operator_trusted_device WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query(this::map)
        .optional();
  }

  public List<Device> activeDevices(long owner, Instant now, Instant idleCutoff) {
    return jdbc.sql(
            """
        SELECT * FROM operator_trusted_device WHERE operator_account_id = :owner
          AND revoked_at IS NULL AND expires_at > :now AND last_active_at > :idle
          ORDER BY created_at DESC, id
        """)
        .param("owner", owner)
        .param("now", Timestamp.from(now))
        .param("idle", Timestamp.from(idleCutoff))
        .query(this::map)
        .list();
  }

  public void addToken(UUID device, String hash) {
    jdbc.sql(
            "INSERT INTO operator_trusted_refresh_token (token_hash, device_id) VALUES (:hash, :id)")
        .param("hash", hash)
        .param("id", device)
        .update();
  }

  public void consume(String hash, Instant now) {
    jdbc.sql(
            "UPDATE operator_trusted_refresh_token SET consumed_at = :now WHERE token_hash = :hash")
        .param("hash", hash)
        .param("now", Timestamp.from(now))
        .update();
  }

  public boolean recordActivity(
      UUID id, long owner, String agent, Instant now, Instant idleCutoff) {
    return jdbc.sql(
                """
        UPDATE operator_trusted_device d SET last_active_at = GREATEST(d.last_active_at, :now)
          FROM operator_account a WHERE d.id = :id AND d.operator_account_id = :owner
          AND a.id = d.operator_account_id AND a.status = 'ACTIVE'
          AND d.user_agent_hash = :agent AND d.revoked_at IS NULL
          AND d.expires_at > :now AND d.last_active_at > :idle
        """)
            .param("id", id)
            .param("owner", owner)
            .param("agent", agent)
            .param("now", Timestamp.from(now))
            .param("idle", Timestamp.from(idleCutoff))
            .update()
        == 1;
  }

  public boolean revoke(UUID id, long owner, Instant now) {
    return jdbc.sql(
                """
        UPDATE operator_trusted_device SET revoked_at = :now
          WHERE id = :id AND operator_account_id = :owner AND revoked_at IS NULL
        """)
            .param("id", id)
            .param("owner", owner)
            .param("now", Timestamp.from(now))
            .update()
        == 1;
  }

  public int revokeAll(long owner, Instant now) {
    return jdbc.sql(
            """
        UPDATE operator_trusted_device SET revoked_at = :now
          WHERE operator_account_id = :owner AND revoked_at IS NULL
        """)
        .param("owner", owner)
        .param("now", Timestamp.from(now))
        .update();
  }

  public int purgeExpired(Instant now) {
    return jdbc.sql(
            """
        DELETE FROM operator_trusted_device WHERE id IN (
          SELECT id FROM operator_trusted_device WHERE expires_at <= :now
            ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED)
        """)
        .param("now", Timestamp.from(now))
        .update();
  }

  private Device map(ResultSet rs, int index) throws SQLException {
    Timestamp revoked = rs.getTimestamp("revoked_at");
    return new Device(
        rs.getObject("id", UUID.class),
        rs.getLong("operator_account_id"),
        rs.getString("label"),
        rs.getString("user_agent_hash"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("last_active_at").toInstant(),
        rs.getTimestamp("expires_at").toInstant(),
        revoked == null ? null : revoked.toInstant());
  }
}
