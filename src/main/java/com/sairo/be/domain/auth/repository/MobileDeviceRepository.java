package com.sairo.be.domain.auth.repository;

import com.sairo.be.global.port.MemberDevicePurge;
import com.sairo.be.global.support.IndependentTransactions;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class MobileDeviceRepository implements MemberDevicePurge {

  public record DeviceRow(
      Long id,
      String platform,
      int appBuild,
      String appVersion,
      String deviceLabel,
      Instant createdAt,
      Instant lastRegisteredAt,
      boolean inserted) {}

  private static final String COLUMNS =
      "id, platform, app_build, app_version, device_label, created_at, last_registered_at";

  private final JdbcClient jdbcClient;
  private final IndependentTransactions independent;

  public MobileDeviceRepository(JdbcClient jdbcClient, IndependentTransactions independent) {
    this.jdbcClient = jdbcClient;
    this.independent = independent;
  }

  public boolean lockApprovedMembership(Long membershipId, Long userId, Long officeId) {
    return jdbcClient
        .sql(
            "SELECT 1 FROM office_membership WHERE id = :id AND user_id = :user AND office_id ="
                + " :office AND status = 'APPROVED' FOR SHARE")
        .param("id", membershipId)
        .param("user", userId)
        .param("office", officeId)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  public long countOthers(Long userId, String tokenHash) {
    return jdbcClient
        .sql("SELECT count(*) FROM mobile_device WHERE user_id = :user AND token_hash <> :hash")
        .param("user", userId)
        .param("hash", tokenHash)
        .query(Long.class)
        .single();
  }

  public DeviceRow upsert(
      Long userId,
      Long officeId,
      String platform,
      String tokenHash,
      String tokenCipher,
      int appBuild,
      String appVersion,
      String deviceLabel,
      String tokenKind,
      String sessionHash,
      Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO mobile_device (user_id, office_id, platform, token_hash, token_cipher,"
                + " app_build, app_version, device_label, token_kind, session_hash,"
                + " created_at, last_registered_at) VALUES"
                + " (:user, :office, :platform, :hash, :cipher, :build, :version, :label, :kind, :session, :now,"
                + " :now) ON CONFLICT (token_hash) DO UPDATE SET user_id = EXCLUDED.user_id,"
                + " office_id = EXCLUDED.office_id, platform = EXCLUDED.platform, token_cipher ="
                + " EXCLUDED.token_cipher, app_build = EXCLUDED.app_build, app_version ="
                + " EXCLUDED.app_version, device_label = EXCLUDED.device_label,"
                + " token_kind = EXCLUDED.token_kind, session_hash = EXCLUDED.session_hash,"
                + " created_at = CASE WHEN mobile_device.user_id = EXCLUDED.user_id THEN"
                + " mobile_device.created_at ELSE EXCLUDED.created_at END,"
                + " last_registered_at = EXCLUDED.last_registered_at RETURNING "
                + COLUMNS
                + ", (xmax = 0) AS inserted")
        .param("user", userId)
        .param("office", officeId)
        .param("platform", platform)
        .param("hash", tokenHash)
        .param("cipher", tokenCipher)
        .param("build", appBuild)
        .param("version", appVersion)
        .param("label", deviceLabel)
        .param("kind", tokenKind)
        .param("session", sessionHash)
        .param("now", Timestamp.from(now))
        .query(
            (rs, i) ->
                new DeviceRow(
                    rs.getLong("id"),
                    rs.getString("platform"),
                    rs.getInt("app_build"),
                    rs.getString("app_version"),
                    rs.getString("device_label"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("last_registered_at").toInstant(),
                    rs.getBoolean("inserted")))
        .single();
  }

  public List<DeviceRow> listOf(Long userId) {
    return jdbcClient
        .sql("SELECT " + COLUMNS + " FROM mobile_device WHERE user_id = :user ORDER BY id")
        .param("user", userId)
        .query(
            (rs, i) ->
                new DeviceRow(
                    rs.getLong("id"),
                    rs.getString("platform"),
                    rs.getInt("app_build"),
                    rs.getString("app_version"),
                    rs.getString("device_label"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("last_registered_at").toInstant(),
                    false))
        .list();
  }

  public boolean deleteOwned(Long deviceId, Long userId) {
    return jdbcClient
            .sql("DELETE FROM mobile_device WHERE id = :id AND user_id = :user")
            .param("id", deviceId)
            .param("user", userId)
            .update()
        > 0;
  }

  public boolean deleteOwnedByHash(String tokenHash, Long userId) {
    return jdbcClient
            .sql("DELETE FROM mobile_device WHERE token_hash = :hash AND user_id = :user")
            .param("hash", tokenHash)
            .param("user", userId)
            .update()
        > 0;
  }

  public static String lockKey(Long userId) {
    return "mobile-device:" + userId;
  }

  public static String sessionLockKey(String sessionHash) {
    return "mobile-device-session:" + sessionHash;
  }

  private static void lockUser(JdbcClient client, Long userId) {
    lock(client, lockKey(userId));
  }

  private static void lock(JdbcClient client, String key) {
    client
        .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
        .param("key", key)
        .query()
        .listOfRows();
  }

  @Override
  public int purgeAll(Long userId) {
    return independent.call(
        client -> {
          lockUser(client, userId);
          return client
              .sql("DELETE FROM mobile_device WHERE user_id = :user")
              .param("user", userId)
              .update();
        });
  }

  @Override
  public int purgeForSession(Long userId, String sessionHash) {
    return independent.call(
        client -> {
          lock(client, sessionLockKey(sessionHash));
          return client
              .sql("DELETE FROM mobile_device WHERE session_hash = :session AND user_id = :user")
              .param("session", sessionHash)
              .param("user", userId)
              .update();
        });
  }

  @Override
  public int purgeForOpaqueSession(Long userId, String opaqueSessionId) {
    return independent.call(
        client -> {
          lockUser(client, userId);
          return client
              .sql(
                  "DELETE FROM mobile_device WHERE user_id = :user AND 's-' ||"
                      + " left(session_hash, 16) = :opaque")
              .param("user", userId)
              .param("opaque", opaqueSessionId)
              .update();
        });
  }

  @Override
  public int moveSession(String previousHash, Long userId, String currentHash) {
    return independent.call(
        client -> {
          lock(client, sessionLockKey(previousHash));
          int removed =
              client
                  .sql(
                      "DELETE FROM mobile_device WHERE session_hash = :previous AND user_id <>"
                          + " :user")
                  .param("previous", previousHash)
                  .param("user", userId)
                  .update();
          client
              .sql(
                  "UPDATE mobile_device SET session_hash = :current WHERE session_hash = :previous"
                      + " AND user_id = :user")
              .param("current", currentHash)
              .param("previous", previousHash)
              .param("user", userId)
              .update();
          return removed;
        });
  }

  @Override
  public int purgeForOffice(Long userId, Long officeId) {
    return independent.call(
        client -> {
          lockUser(client, userId);
          return client
              .sql("DELETE FROM mobile_device WHERE user_id = :user AND office_id = :office")
              .param("user", userId)
              .param("office", officeId)
              .update();
        });
  }
}
