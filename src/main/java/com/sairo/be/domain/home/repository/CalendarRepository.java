package com.sairo.be.domain.home.repository;

import com.sairo.be.global.support.TimeRules;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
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
      LocalDate today,
      Long sharedViewer) {}

  public record Cursor(LocalDate date, long timeMicros, int kind, long id) {}

  public record CountRow(Kind kind, LocalDate date, long count) {}

  public record ItemRow(
      Kind kind,
      long id,
      Long parentId,
      LocalDate date,
      long timeMicros,
      Instant startAt,
      Instant endAt,
      String title,
      String status,
      long memberId,
      boolean done,
      String taskKind) {}

  private static final String SEOUL = " AT TIME ZONE 'Asia/Seoul')";
  private static final String CONTRACT_OPEN =
      " AND c.contract_status IN ('SIGNED','ENDED') AND c.duplicate_excluded_at IS NULL";
  private static final String PAID =
      """
      (SELECT coalesce(sum(t.actual_amount), 0) FROM contract_payment_transaction t
       WHERE t.schedule_id = s.id AND NOT EXISTS (SELECT 1 FROM contract_payment_transaction x
                                                  WHERE x.supersedes_transaction_id = t.id))
      """;

  private static final String NOT_DONE = "false";
  private static final String BILLED =
      """
      coalesce((SELECT r.total_amount FROM contract_fee_revision r
       WHERE r.fee_id = f.id AND NOT EXISTS (SELECT 1 FROM contract_fee_revision x
                                             WHERE x.supersedes_revision_id = r.id)
       ORDER BY r.effective_date <= :today DESC,
                CASE WHEN r.effective_date <= :today THEN r.effective_date END DESC,
                CASE WHEN r.effective_date <= :today THEN r.id END DESC,
                r.effective_date, r.id LIMIT 1), f.total_amount)
      """;
  private static final String RECEIVED =
      """
      (SELECT coalesce(sum(CASE t.transaction_type WHEN 'RECEIPT' THEN t.amount
                                                   WHEN 'REFUND' THEN -t.amount ELSE 0 END), 0)
       FROM contract_fee_transaction t
       WHERE t.fee_id = f.id AND NOT EXISTS (SELECT 1 FROM contract_fee_transaction x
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
      params.put("afterTime", after.timeMicros());
      params.put(
          "afterAt",
          Timestamp.from(
              TimeRules.startOfDisplayDay(after.date())
                  .plus(after.timeMicros(), ChronoUnit.MICROS)));
      params.put("afterKind", after.kind());
      params.put("afterId", after.id());
    }
    String union =
        filter.kinds().stream()
            .map(kind -> branch(kind, filter, after != null))
            .collect(Collectors.joining(" UNION ALL "));
    return jdbcClient
        .sql(
            "SELECT e.* FROM ("
                + union
                + ") e ORDER BY e.day, e.time_micros, e.kind, e.id LIMIT :limit")
        .params(params)
        .query(
            (rs, rowNum) ->
                new ItemRow(
                    Kind.values()[rs.getInt("kind")],
                    rs.getLong("id"),
                    rs.getObject("parent_id", Long.class),
                    rs.getObject("day", LocalDate.class),
                    rs.getLong("time_micros"),
                    TaskRepository.instant(rs, "start_at"),
                    TaskRepository.instant(rs, "end_at"),
                    rs.getString("title"),
                    rs.getString("status"),
                    rs.getLong("member"),
                    rs.getBoolean("done"),
                    rs.getString("task_kind")))
        .list();
  }

  private static String branch(Kind kind, Filter filter, boolean after) {
    Source source = source(kind, filter);
    boolean visit = kind == Kind.VISIT;
    String seek =
        after
            ? visit
                ? " AND si.scheduled_start_at >= :afterAt AND (si.scheduled_start_at, "
                    + kind.ordinal()
                    + ", si.id) > (:afterAt, :afterKind, :afterId)"
                : " AND ("
                    + source.day()
                    + ", "
                    + source.timeMicros()
                    + ", "
                    + kind.ordinal()
                    + ", "
                    + source.id()
                    + ") > (CAST(:afterDay AS date), :afterTime, :afterKind, :afterId)"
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
        + source.timeMicros()
        + " AS time_micros, "
        + source.startEnd()
        + ", "
        + source.title()
        + " AS title, "
        + source.status()
        + " AS status, "
        + source.member()
        + " AS member, "
        + source.done()
        + " AS done, "
        + (kind == Kind.TASK ? "t.task_kind::text" : "NULL::text")
        + " AS task_kind FROM "
        + source.from()
        + source.where()
        + seek
        + " ORDER BY "
        + (visit ? visitOrder(filter) : "4, 5, 2")
        + " LIMIT :limit)";
  }

  // 완료 포함 조회가 id까지 담은 전체 색인을 고르면 취소한 방문을 모두 지나가므로 취소를 뺀 색인을 고르게 한다.
  private static String visitOrder(Filter filter) {
    return filter.includeDone() && filter.memberId() == null
        ? "si.scheduled_start_at, si.id + 0"
        : "si.scheduled_start_at, si.id";
  }

  private record Source(
      String id,
      String parent,
      String day,
      String timeMicros,
      String startEnd,
      String title,
      String status,
      String member,
      String countFrom,
      String from,
      String where,
      String done) {

    Source filtered(boolean includeDone) {
      return includeDone || NOT_DONE.equals(done)
          ? this
          : new Source(
              id,
              parent,
              day,
              timeMicros,
              startEnd,
              title,
              status,
              member,
              countFrom,
              from,
              where + " AND NOT (" + done + ")",
              done);
    }
  }

  private static Source source(Kind kind, Filter filter) {
    return allSource(kind, filter).filtered(filter.includeDone());
  }

  private static Source allSource(Kind kind, Filter filter) {
    boolean member = filter.memberId() != null;
    return switch (kind) {
      case TASK ->
          new Source(
              "t.id",
              "NULL::bigint",
              "t.due_date",
              "coalesce(extract(epoch FROM t.due_time) * 1000000, -1)::bigint",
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
                  + (member ? " AND t.assignee_membership_id = :member" : "")
                  + SharedTaskScope.condition(filter.sharedViewer()),
              "t.status = 'DONE'");
      case VISIT -> {
        String base =
            "visit_schedule_item si"
                + " JOIN visit_coordination vc ON vc.id = si.coordination_id AND vc.office_id ="
                + " si.office_id";
        yield new Source(
            "si.id",
            "si.coordination_id",
            "(si.scheduled_start_at" + SEOUL + "::date",
            "(extract(epoch FROM (si.scheduled_start_at" + SEOUL + "::time) * 1000000)::bigint",
            "si.scheduled_start_at AS start_at, si.scheduled_end_at AS end_at",
            "coalesce(p.name, '방문')",
            "si.result",
            "vc.manager_membership_id",
            member ? base : "visit_schedule_item si",
            base
                + " JOIN visit_candidate_property vcp ON vcp.id = si.candidate_property_id AND"
                + " vcp.coordination_id = vc.id"
                + " LEFT JOIN property p ON p.id = vcp.property_id AND p.office_id = si.office_id",
            " WHERE si.office_id = :office"
                + (filter.includeDone() ? " AND si.result <> 'CANCELLED'" : "")
                + " AND si.scheduled_start_at >= :start AND si.scheduled_start_at < :end"
                + (member ? " AND vc.manager_membership_id = :member" : ""),
            "si.result <> 'SCHEDULED'");
      }
      case CONTRACT_SIGNED -> contract("c.signed_date", NOT_DONE, filter);
      case BALANCE_DUE ->
          contract(
              "c.balance_due_date",
              "coalesce((SELECT bool_and("
                  + PAID
                  + " >= s.scheduled_amount) FROM contract_payment_schedule s WHERE s.contract_id ="
                  + " c.id AND s.installment_type = 'BALANCE'), false)",
              filter);
      case LEASE_START -> contract("c.lease_start_date", NOT_DONE, filter);
      case LEASE_END -> contract("c.lease_end_date", NOT_DONE, filter);
      case PAYMENT_DUE ->
          child(
              "contract_payment_schedule s",
              "s.contract_id",
              "s.id",
              "s.scheduled_date",
              "CASE WHEN "
                  + PAID
                  + " = 0 THEN 'UNPAID' WHEN "
                  + PAID
                  + " < s.scheduled_amount THEN 'PARTIAL' ELSE 'PAID' END",
              " AND (s.installment_type <> 'BALANCE' OR s.scheduled_date IS DISTINCT FROM"
                  + " c.balance_due_date)",
              PAID + " >= s.scheduled_amount",
              filter);
      case FEE_DUE ->
          child(
              "contract_fee f",
              "f.contract_id",
              "f.id",
              "f.due_at",
              "CASE WHEN "
                  + RECEIVED
                  + " >= "
                  + BILLED
                  + " THEN 'PAID' WHEN "
                  + RECEIVED
                  + " > 0 THEN 'PARTIAL' ELSE 'UNPAID' END",
              "",
              RECEIVED + " >= " + BILLED,
              filter);
    };
  }

  private static Source contract(String day, String done, Filter filter) {
    return contractSource("c.id", day, "c.contract_status", "contract c", "", done, filter);
  }

  private static Source child(
      String table,
      String contractId,
      String id,
      String day,
      String status,
      String extra,
      String done,
      Filter filter) {
    return contractSource(
        id, day, status, table + " JOIN contract c ON c.id = " + contractId, extra, done, filter);
  }

  private static Source contractSource(
      String id, String day, String status, String from, String extra, String done, Filter filter) {
    return new Source(
        id,
        "c.id",
        day,
        "-1::bigint",
        "NULL::timestamptz AS start_at, NULL::timestamptz AS end_at",
        "p.name",
        status,
        "c.managing_membership_id",
        from,
        from + " JOIN property p ON p.id = c.property_id",
        " WHERE c.office_id = :office AND "
            + day
            + " BETWEEN :from AND :to"
            + CONTRACT_OPEN
            + extra
            + (filter.memberId() != null ? " AND c.managing_membership_id = :member" : ""),
        done);
  }

  private static Map<String, Object> params(Filter filter, LocalDate from) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", filter.officeId());
    params.put("from", from);
    params.put("to", filter.to());
    params.put("today", filter.today());
    params.put("start", Timestamp.from(TimeRules.startOfDisplayDay(from)));
    params.put("end", Timestamp.from(TimeRules.endOfDisplayDayExclusive(filter.to())));
    if (filter.memberId() != null) {
      params.put("member", filter.memberId());
    }
    if (filter.sharedViewer() != null) {
      params.put("taskViewer", filter.sharedViewer());
    }
    return params;
  }
}
