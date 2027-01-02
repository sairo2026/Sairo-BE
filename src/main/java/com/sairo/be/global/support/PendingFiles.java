package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Repository
public class PendingFiles {

  public static final int MAX_ATTEMPTS = 10;
  private static final Duration RESERVATION = Duration.ofHours(1);
  private static final int MAX_DELAY_HOURS = 24;
  private static final String UUID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

  public enum Kind {
    PROPERTY_PHOTO("properties/[1-9][0-9]*/" + UUID + "\\.(jpg|png|webp)"),
    UPLOAD_PART(
        "(contracts|office-registration|properties|import-batches)/[1-9][0-9]*/uploads/[1-9][0-9]*/"
            + UUID),
    CONTRACT_DOCUMENT("contracts/[1-9][0-9]*/documents/" + UUID + "\\.(pdf|jpg|png)"),
    SUPPORT_ATTACHMENT("support-inquiries/[1-9][0-9]*/" + UUID + "\\.(pdf|jpg|jpeg|png)");

    private final Pattern key;

    Kind(String key) {
      this.key = Pattern.compile(key);
    }

    public boolean owns(String objectKey) {
      return key.matcher(objectKey).matches();
    }

    public String wholeKey() {
      return "^(" + key.pattern() + ")$";
    }
  }

  public record PendingFile(Kind kind, long targetId, String objectKey) {}

  private static final String ONE =
      " WHERE target_type = :type AND target_id = :target AND object_key = :key";

  private final JdbcClient jdbc;

  public PendingFiles(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private JdbcClient.StatementSpec with(PendingFile file, String sql) {
    return jdbc.sql(sql)
        .param("type", file.kind().name())
        .param("target", file.targetId())
        .param("key", file.objectKey());
  }

  public void enqueue(PendingFile file) {
    with(
            file,
            "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
                + " VALUES (:type, :target, :key) ON CONFLICT DO NOTHING")
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void reserve(PendingFile file) {
    CleanupTimeLimit.apply(jdbc);
    with(
            file,
            "INSERT INTO deletion_pending_object (target_type, target_id, object_key,"
                + " next_attempt_at) VALUES (:type, :target, :key,"
                + " now() + :seconds * interval '1 second')")
        .param("seconds", RESERVATION.toSeconds())
        .update();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void register(PendingFile file) {
    int reserved =
        with(file, "DELETE FROM deletion_pending_object" + ONE + " AND attempt_count = 0").update();
    if (reserved != 1) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public List<PendingFile> findDue(Kind kind, int limit) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            """
            SELECT target_id, object_key FROM deletion_pending_object
            WHERE target_type = :type AND next_attempt_at <= now() AND attempt_count < :max
            ORDER BY next_attempt_at, target_id LIMIT :limit
            """)
        .param("type", kind.name())
        .param("max", MAX_ATTEMPTS)
        .param("limit", limit)
        .query(
            (rs, n) -> new PendingFile(kind, rs.getLong("target_id"), rs.getString("object_key")))
        .list();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public boolean isUsed(String objectKey) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql("SELECT public.sairo_stored_file_in_use(:key)")
        .param("key", objectKey)
        .query(Boolean.class)
        .single();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Optional<Integer> claim(PendingFile file, boolean dueOnly) {
    CleanupTimeLimit.apply(jdbc);
    return with(
            file,
            "UPDATE deletion_pending_object SET attempt_count = attempt_count + 1,"
                + " next_attempt_at = now()"
                + " + least(power(2, attempt_count), :hours) * interval '1 hour'"
                + ONE
                + " AND attempt_count < :max AND (NOT :due OR next_attempt_at <= now())"
                + " RETURNING attempt_count")
        .param("hours", MAX_DELAY_HOURS)
        .param("max", MAX_ATTEMPTS)
        .param("due", dueOnly)
        .query(Integer.class)
        .optional();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void giveUp(PendingFile file) {
    CleanupTimeLimit.apply(jdbc);
    with(file, "UPDATE deletion_pending_object SET attempt_count = :max" + ONE)
        .param("max", MAX_ATTEMPTS)
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void expedite(PendingFile file) {
    CleanupTimeLimit.apply(jdbc);
    with(
            file,
            "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
                + " VALUES (:type, :target, :key) ON CONFLICT (target_type, target_id, object_key)"
                + " DO UPDATE SET next_attempt_at = now()")
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void complete(PendingFile file) {
    CleanupTimeLimit.apply(jdbc);
    with(file, "DELETE FROM deletion_pending_object" + ONE).update();
  }
}
