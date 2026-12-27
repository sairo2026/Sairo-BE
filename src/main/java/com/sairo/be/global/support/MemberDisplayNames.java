package com.sairo.be.global.support;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class MemberDisplayNames {

  private final JdbcClient jdbcClient;

  public MemberDisplayNames(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Map<Long, String> names(Long officeId, Collection<Long> membershipIds) {
    Map<Long, String> names = new HashMap<>();
    var ids = new HashSet<>(membershipIds);
    ids.remove(null);
    if (ids.isEmpty()) {
      return names;
    }
    jdbcClient
        .sql(
            "SELECT m.id, u.name, (u.account_status = 'WITHDRAWN') AS withdrawn,"
                + " m.withdrawn_alias_no FROM office_membership m JOIN app_user u ON u.id ="
                + " m.user_id WHERE m.office_id = :office AND m.id IN (:ids)")
        .param("office", officeId)
        .param("ids", ids)
        .query(
            (rs, rowNum) -> {
              names.put(
                  rs.getLong("id"),
                  WithdrawnMemberDisplay.name(
                      rs.getBoolean("withdrawn"),
                      rs.getString("name"),
                      rs.getObject("withdrawn_alias_no", Integer.class)));
              return null;
            })
        .list();
    return names;
  }
}
