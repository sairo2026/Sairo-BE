package com.sairo.be.global.security.scope;

import com.sairo.be.global.security.scope.RecordScope.Level;
import com.sairo.be.global.security.scope.RecordScope.Target;
import java.util.Map;

public final class RecordScopeSql {

  public static final String HIDDEN_CUSTOMER = "권한 없는 고객";
  public static final String HIDDEN_PROPERTY = "권한 없는 매물";

  private static final Map<String, String> AUTO_TITLES =
      Map.of(
          "VISIT", "방문 안내 · ",
          "CONTRACT_BALANCE", "잔금 예정 · ",
          "CONTRACT_MATURITY", "임대 만기 · ");
  private static final String OFFICE = "scopeOffice";
  private static final String MEMBER = "scopeMember";

  private RecordScopeSql() {}

  public static void bind(Map<String, Object> params, long officeId, long membershipId) {
    params.put(OFFICE, officeId);
    params.put(MEMBER, membershipId);
  }

  public static String visibleCustomers() {
    return visibleIds("customer", Target.CUSTOMER);
  }

  public static String visibleProperties() {
    return visibleIds("property", Target.PROPERTY);
  }

  private static String visibleIds(String table, Target target) {
    return "(SELECT mine.id FROM "
        + table
        + " mine WHERE mine.office_id = :scopeOffice AND mine.managing_membership_id = :scopeMember"
        + " UNION ALL SELECT ws.target_id FROM work_share ws WHERE ws.office_id = :scopeOffice"
        + " AND ws.membership_id = :scopeMember AND ws.target_type = '"
        + target
        + "')";
  }

  public static String customerName(String name, String customerId, Long member) {
    return member == null
        ? name
        : "CASE WHEN "
            + customerId
            + " IS NULL OR "
            + allowed(Target.CUSTOMER, customerId, Level.VIEW)
            + " THEN "
            + name
            + " ELSE '"
            + HIDDEN_CUSTOMER
            + "' END";
  }

  public static String propertyName(String name, String propertyId, Long member) {
    return member == null
        ? name
        : "CASE WHEN "
            + hiddenProperty(propertyId)
            + " THEN '"
            + HIDDEN_PROPERTY
            + "' ELSE "
            + name
            + " END";
  }

  public static String hiddenProperty(String propertyId) {
    return "EXISTS (SELECT 1 FROM property hidden WHERE hidden.id = "
        + propertyId
        + " AND hidden.office_id = :scopeOffice AND NOT "
        + holder("hidden", "managing_membership_id", Target.PROPERTY, Level.VIEW)
        + ")";
  }

  public static String visibleCustomer(String customerId) {
    return allowed(Target.CUSTOMER, customerId, Level.VIEW);
  }

  public static String visibleTask(Long member) {
    return member == null
        ? ""
        : " AND (t.assignee_membership_id = :scopeMember OR t.id IN (SELECT ws.target_id FROM"
            + " work_share ws WHERE ws.office_id = :scopeOffice AND ws.membership_id ="
            + " :scopeMember AND ws.target_type = 'TASK'))";
  }

  public static String taskTitle(Long member) {
    if (member == null) {
      return "t.title";
    }
    StringBuilder label = new StringBuilder("CASE t.source_type");
    AUTO_TITLES.forEach(
        (type, prefix) ->
            label
                .append(" WHEN '")
                .append(type)
                .append("' THEN '")
                .append(prefix)
                .append(HIDDEN_PROPERTY)
                .append("'"));
    return "CASE WHEN t.source_type <> 'MANUAL' AND "
        + hiddenProperty("t.related_property_id")
        + " THEN coalesce("
        + label
        + " END, '"
        + HIDDEN_PROPERTY
        + "') ELSE t.title END";
  }

  public static String hiddenTaskTitle(String sourceType) {
    return AUTO_TITLES.getOrDefault(sourceType, "") + HIDDEN_PROPERTY;
  }

  public static String hiddenFrom(Target target, String alias, String column, String member) {
    return "NOT " + holder(alias, column, target, Level.VIEW).replace(":" + MEMBER, member);
  }

  static String allowed(Target target, String id, Level level) {
    return switch (target) {
      case CUSTOMER ->
          "EXISTS (WITH RECURSIVE up(id) AS (SELECT CAST("
              + id
              + " AS bigint) UNION SELECT edge.primary_customer_id FROM up JOIN"
              + " customer_merge_log edge ON edge.merged_customer_id = up.id AND edge.office_id ="
              + " :scopeOffice) SELECT 1 FROM up JOIN customer held ON held.id = up.id WHERE"
              + " held.office_id = :scopeOffice AND NOT EXISTS (SELECT 1 FROM customer_merge_log"
              + " later WHERE later.merged_customer_id = held.id) AND "
              + holder("held", "managing_membership_id", target, level)
              + ")";
      case PROPERTY -> held("property", "managing_membership_id", target, id, level);
      case TASK -> held("task", "assignee_membership_id", target, id, level);
      case CONTRACT -> held("contract", "managing_membership_id", target, id, level);
      case VISIT -> held("visit_coordination", "manager_membership_id", target, id, level);
    };
  }

  private static String held(String table, String column, Target target, String id, Level level) {
    return "EXISTS (SELECT 1 FROM "
        + table
        + " held WHERE held.id = "
        + id
        + " AND held.office_id = :scopeOffice AND "
        + holder("held", column, target, level)
        + ")";
  }

  private static String holder(String alias, String column, Target target, Level level) {
    String mine = "coalesce(" + alias + "." + column + " = :scopeMember, false)";
    if (level == Level.MANAGE || target == Target.CONTRACT || target == Target.VISIT) {
      return "(" + mine + ")";
    }
    String shared =
        " OR EXISTS (SELECT 1 FROM work_share ws WHERE ws.target_type = '"
            + target
            + "' AND ws.target_id = "
            + alias
            + ".id AND ws.membership_id = :scopeMember AND ws.office_id = :scopeOffice"
            + (level == Level.EDIT ? " AND ws.can_edit" : "")
            + ")";
    String waiting =
        target == Target.TASK && level == Level.VIEW
            ? " OR EXISTS (SELECT 1 FROM open_task waiting WHERE waiting.task_id = "
                + alias
                + ".id AND waiting.office_id = :scopeOffice AND waiting.claimed_by_membership_id"
                + " IS NULL AND waiting.opened_by_membership_id = "
                + alias
                + "."
                + column
                + ")"
            : "";
    return "(" + mine + shared + waiting + ")";
  }
}
