package com.sairo.be.global.support;

import com.sairo.be.global.security.StaffPrincipal;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class RecordChangeEvents {

  public static final String CUSTOMER = "CUSTOMER";
  public static final String PROPERTY = "PROPERTY";

  private final JdbcClient jdbcClient;
  private final Clock clock;

  public RecordChangeEvents(JdbcClient jdbcClient, Clock clock) {
    this.jdbcClient = jdbcClient;
    this.clock = clock;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(
      StaffPrincipal principal, String targetType, long targetId, Collection<String> fields) {
    if (fields.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            "INSERT INTO record_change_event (office_id, target_type, target_id,"
                + " actor_membership_id, changed_fields, changed_at) VALUES (:office, :type,"
                + " :target, :actor, string_to_array(:fields, ','), :now)")
        .param("office", principal.officeId())
        .param("type", targetType)
        .param("target", targetId)
        .param("actor", principal.membershipId())
        .param("fields", String.join(",", new TreeSet<>(fields)))
        .param("now", Timestamp.from(clock.instant()))
        .update();
  }

  public static Set<String> changed(Map<String, Object> before, Map<String, Object> after) {
    Set<String> fields = new TreeSet<>();
    after.forEach(
        (field, value) -> {
          if (!same(before.get(field), value)) {
            fields.add(field);
          }
        });
    return fields;
  }

  private static boolean same(Object before, Object after) {
    return before instanceof BigDecimal left && after instanceof BigDecimal right
        ? left.compareTo(right) == 0
        : Objects.equals(before, after);
  }
}
