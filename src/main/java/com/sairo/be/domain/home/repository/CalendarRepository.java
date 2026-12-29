package com.sairo.be.domain.home.repository;

import com.sairo.be.global.security.scope.RecordScopeSql;
import com.sairo.be.global.support.TimeRules;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CalendarRepository {

  public enum Kind {
    TASK(0),
    VISIT(1),
    CONTRACT_SIGNED(2),
    PAYMENT_DUE(2),
    BALANCE_DUE(2),
    LEASE_START(2),
    LEASE_END(2),
    FEE_DUE(3);

    private final int group;

    Kind(int group) {
      this.group = group;
    }

    public int group() {
      return group;
    }

    public boolean contractSide() {
      return group > 1;
    }
  }

  public record Filter(
      long officeId,
      Long memberId,
      LocalDate from,
      LocalDate to,
      Set<Kind> kinds,
      boolean includeDone,
      Long visibleTo) {}

  public record Cursor(LocalDate date, int minute, int kind, long id) {}

  public record CountRow(Kind kind, LocalDate date, long count) {}

  public record ItemRow(
      Kind kind,
      long id,
      Long parentId,
      LocalDate date,
      int minute,
      Instant startAt,
      Instant endAt,
      String title,
      String status,
      long memberId,
      boolean done) {}

  private static final String SEOUL = " AT TIME ZONE 'Asia/Seoul')";
  private static final String CONTRACT_OPEN =
      " AND c.contract_status IN ('SIGNED','ENDED') AND c.duplicate_excluded_at IS NULL";
  private static final String PAID =
      """
      (SELECT coalesce(sum(t.actual_amount), 0) FROM contract_payment_transaction t
       WHERE t.schedule_id = s.id AND NOT EXISTS (SELECT 1 FROM contract_payment_transaction x
                                                  WHERE x.supersedes_transaction_id = t.id))
      """;

  private final JdbcClient jdbcClient;

  public CalendarRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<CountRow> counts(Filter filter) {
    String union =
        filter.kinds().stream()
            .map(
                kind -> {
                  Source source = source(kind, filter);
                  return "SELECT "
                      + kind.ordinal()
                      + " AS kind, "
                      + source.day()
                      + " AS day, count(*) AS cnt FROM "
                      + source.countFrom()
                      + source.where()
                      + " GROUP BY 2";
                })
            .collect(Collectors.joining(" UNION ALL "));
    return jdbcClient
        .sql(union)
        .params(params(filter, filter.from()))
        .query(
            (rs, rowNum) ->
                new CountRow(
                    Kind.values()[rs.getInt("kind")],
                    rs.getObject("day", LocalDate.class),
                    rs.getLong("cnt")))
        .list();
  }

  public List<ItemRow> items(Filter filter, Cursor after, int limit) {
    LocalDate from =
        after == null || after.date().isBefore(filter.from()) ? filter.from() : after.date();
    Map<String, Object> params = params(filter, from);
    params.put("limit", limit);
    if (after != null) {
      params.put("afterDay", after.date());
      params.put("afterMinute", after.minute());
      params.put("afterKind", after.kind());
      params.put("afterId", after.id());
    }
    String union =
        filter.kinds().stream()
            .map(kind -> branch(kind, filter, after != null))
            .collect(Collectors.joining(" UNION ALL "));
    return jdbcClient
        .sql(
            "SELECT e.*, CASE e.kind WHEN 0 THEN e.status = 'DONE' WHEN 1 THEN e.status <>"
                + " 'SCHEDULED' WHEN 3 THEN (SELECT "
                + PAID
                + " >= s.scheduled_amount FROM contract_payment_schedule s WHERE s.id = e.id)"
                + " WHEN 4 THEN coalesce((SELECT bool_and("
                + PAID
                + " >= s.scheduled_amount) FROM contract_payment_schedule s WHERE s.contract_id ="
                + " e.id AND s.installment_type = 'BALANCE'), false) WHEN 7 THEN e.status ="
                + " 'COMPLETE' ELSE false END AS done FROM ("
                + union
                + ") e ORDER BY e.day, e.minute, e.kind, e.id LIMIT :limit")
        .params(params)
        .query(
            (rs, rowNum) ->
                new ItemRow(
                    Kind.values()[rs.getInt("kind")],
                    rs.getLong("id"),
                    rs.getObject("parent_id", Long.class),
                    rs.getObject("day", LocalDate.class),
                    rs.getInt("minute"),
                    TaskRepository.instant(rs, "start_at"),
                    TaskRepository.instant(rs, "end_at"),
                    rs.getString("title"),
                    rs.getString("status"),
                    rs.getLong("member"),
                    rs.getBoolean("done")))
        .list();
  }

  private static String branch(Kind kind, Filter filter, boolean after) {
    Source source = source(kind, filter);
    String seek =
        after
            ? " AND ("
                + source.day()
                + ", "
                + source.minute()
                + ", "
                + kind.ordinal()
                + ", "
                + source.id()
                + ") > (CAST(:afterDay AS date), :afterMinute, :afterKind, :afterId)"
            : "";
    return "(SELECT "
        + kind.ordinal()
        + " AS kind, "
        + source.id()
        + " AS id, "
        + source.parent()
        + " AS parent_id, "
        + source.day()
        + " AS day, "
        + source.minute()
        + " AS minute, "
        + source.startEnd()
        + ", "
        + source.title()
        + " AS title, "
        + source.status()
        + " AS status, "
        + source.member()
        + " AS member FROM "
        + source.from()
        + source.where()
        + seek
        + " ORDER BY 4, 5, 2 LIMIT :limit)";
  }

  private record Source(
      String id,
      String parent,
      String day,
      String minute,
      String startEnd,
      String title,
      String status,
      String member,
      String countFrom,
      String from,
      String where) {}

  private static Source source(Kind kind, Filter filter) {
    boolean member = filter.memberId() != null;
    return switch (kind) {
      case TASK ->
          new Source(
              "t.id",
              "NULL::bigint",
              "t.due_date",
              "coalesce(extract(hour FROM t.due_time) * 60 + extract(minute FROM t.due_time),"
                  + " -1)::int",
              "NULL::timestamptz AS start_at, NULL::timestamptz AS end_at",
              "t.title",
              "t.status",
              "t.assignee_membership_id",
              "task t",
              "task t",
              " WHERE t.office_id = :office AND t.status "
                  + (filter.includeDone() ? "IN ('TODO','DONE')" : "= 'TODO'")
                  + " AND t.due_date BETWEEN :from AND :to"
                  + " AND t.source_type NOT IN ('CONTRACT_BALANCE','CONTRACT_MATURITY')"
                  + (member ? " AND t.assignee_membership_id = :member" : ""));
      case VISIT -> {
        String base =
            "visit_schedule_item si"
                + " JOIN visit_coordination vc ON vc.id = si.coordination_id AND vc.office_id ="
                + " si.office_id";
        yield new Source(
            "si.id",
            "si.coordination_id",
            "(si.scheduled_start_at" + SEOUL + "::date",
            "(extract(hour FROM si.scheduled_start_at AT TIME ZONE 'Asia/Seoul') * 60 +"
                + " extract(minute FROM si.scheduled_start_at AT TIME ZONE 'Asia/Seoul'))::int",
            "si.scheduled_start_at AS start_at, si.scheduled_end_at AS end_at",
            RecordScopeSql.propertyName("coalesce(p.name, '방문')", "p.id", filter.visibleTo()),
            "si.result",
            "vc.manager_membership_id",
            member ? base : "visit_schedule_item si",
            base
                + " JOIN visit_candidate_property vcp ON vcp.id = si.candidate_property_id"
                + " LEFT JOIN property p ON p.id = vcp.property_id AND p.office_id = si.office_id",
            " WHERE si.office_id = :office AND si.result <> 'CANCELLED'"
                + " AND si.scheduled_start_at >= :start AND si.scheduled_start_at < :end"
                + (member ? " AND vc.manager_membership_id = :member" : ""));
      }
      case CONTRACT_SIGNED -> contract("c.signed_date", filter);
      case BALANCE_DUE -> contract("c.balance_due_date", filter);
      case LEASE_START -> contract("c.lease_start_date", filter);
      case LEASE_END -> contract("c.lease_end_date", filter);
      case PAYMENT_DUE ->
          child(
              "contract_payment_schedule s",
              "s.contract_id",
              "s.id",
              "s.scheduled_date",
              "c.contract_status",
              " AND s.installment_type <> 'BALANCE'",
              filter);
      case FEE_DUE ->
          child(
              "contract_fee f",
              "f.contract_id",
              "f.id",
              "f.due_at",
              "c.settlement_status",
              "",
              filter);
    };
  }

  private static Source contract(String day, Filter filter) {
    return contractSource("c.id", day, "c.contract_status", "contract c", "", filter);
  }

  private static Source child(
      String table,
      String contractId,
      String id,
      String day,
      String status,
      String extra,
      Filter filter) {
    return contractSource(
        id, day, status, table + " JOIN contract c ON c.id = " + contractId, extra, filter);
  }

  private static Source contractSource(
      String id, String day, String status, String from, String extra, Filter filter) {
    return new Source(
        id,
        "c.id",
        day,
        "-1",
        "NULL::timestamptz AS start_at, NULL::timestamptz AS end_at",
        RecordScopeSql.propertyName("p.name", "p.id", filter.visibleTo()),
        status,
        "c.managing_membership_id",
        from,
        from + " JOIN property p ON p.id = c.property_id",
        " WHERE c.office_id = :office AND "
            + day
            + " BETWEEN :from AND :to"
            + CONTRACT_OPEN
            + extra
            + (filter.memberId() != null ? " AND c.managing_membership_id = :member" : ""));
  }

  private static Map<String, Object> params(Filter filter, LocalDate from) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", filter.officeId());
    params.put("from", from);
    params.put("to", filter.to());
    params.put("start", Timestamp.from(TimeRules.startOfDisplayDay(from)));
    params.put("end", Timestamp.from(TimeRules.endOfDisplayDayExclusive(filter.to())));
    if (filter.memberId() != null) {
      params.put("member", filter.memberId());
    }
    if (filter.visibleTo() != null) {
      RecordScopeSql.bind(params, filter.officeId(), filter.visibleTo());
    }
    return params;
  }
}
