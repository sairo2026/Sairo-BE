package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.sairo.be.domain.contract.repository.ContractSliceSort;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.SliceCursor;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.SessionTestSupport;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.SessionRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@PerfTest
@SuppressWarnings("rawtypes")
class ContractSlicePerformanceTest {

  private static final int ITERATIONS = 40;
  private static final int USERS = 10;
  private static final int PER_USER = 8;
  private static final long BUDGET_NANOS = 20_000_000_000L;
  private static final Instant UNDATED = Instant.ofEpochSecond(253_402_300_799L);
  private static final String SIGNED = "signed_date";
  private static final String BALANCE = "balance_due_date";

  private record Case(String name, String criteria, String cursor, String url) {}

  private record Variant(String name, List<String> statements) {}

  @Autowired private MockMvc mockMvc;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private SessionRepository sessionRepository;

  private long office;
  private long member;
  private Cookie owner;
  private int errors;

  @Test
  void 계약이_많은_사무소의_이어_읽기_시간과_실행계획을_남긴다() throws Exception {
    Map<String, Object> large =
        jdbc.queryForMap(
            "SELECT office_id, first_member_id FROM perf_seed_office WHERE kind = 'LARGE'");
    office = ((Number) large.get("office_id")).longValue();
    member = ((Number) large.get("first_member_id")).longValue();
    long user =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ?", Long.class, member);
    SessionTestSupport sessions = new SessionTestSupport(sessionRepository);
    owner =
        sessions.cookie(
            sessions.createMemberSession(
                new StaffPrincipal(user, member, office, "시험회원", StaffRole.OWNER),
                Instant.now(),
                Instant.now()));
    jdbc.update(
        "UPDATE contract SET managing_membership_id = ? WHERE id IN (SELECT id FROM contract WHERE"
            + " office_id = ? ORDER BY created_at, id LIMIT 30)",
        member + 5,
        office);
    administer("VACUUM ANALYZE contract");
    print(
        "contracts office="
            + jdbc.queryForObject(
                "SELECT count(*) FROM contract WHERE office_id = ?", Long.class, office)
            + " all="
            + jdbc.queryForObject("SELECT count(*) FROM contract", Long.class)
            + " properties="
            + jdbc.queryForObject("SELECT count(*) FROM property", Long.class)
            + " parties="
            + jdbc.queryForObject("SELECT count(*) FROM contract_party", Long.class));
    boolean search = "search".equals(System.getenv("CONTRACT_SLICE_SHARD"));
    List<Case> cases = search ? searches() : lists();
    for (Variant variant : variants()) {
      for (String statement : variant.statements()) {
        long start = System.nanoTime();
        administer(statement);
        print(variant.name() + " " + millis(start) + "ms " + statement);
      }
      administer("ANALYZE contract");
      for (Case one : cases) {
        measure(variant.name(), one, search ? 500 : 300);
      }
    }
    for (Map<String, Object> index :
        jdbc.queryForList(
            "SELECT indexrelname AS name, pg_relation_size(indexrelid) AS bytes FROM"
                + " pg_stat_user_indexes WHERE relname = 'contract' ORDER BY 1")) {
      print("index " + index.get("name") + " bytes=" + index.get("bytes"));
    }
    assertThat(errors).isZero();
  }

  private static List<Variant> variants() {
    return List.of(
        new Variant("current", List.of()),
        new Variant(
            "calendar",
            List.of(
                "CREATE INDEX ix_contract_office_signed_date ON contract (office_id, signed_date)"
                    + " WHERE signed_date IS NOT NULL AND duplicate_excluded_at IS NULL",
                "CREATE INDEX ix_contract_office_balance_due ON contract (office_id,"
                    + " balance_due_date) WHERE balance_due_date IS NOT NULL AND"
                    + " duplicate_excluded_at IS NULL")),
        new Variant(
            "composite",
            List.of(
                "DROP INDEX ix_contract_office_signed_date",
                "DROP INDEX ix_contract_office_balance_due",
                "CREATE INDEX ix_perf_contract_signed ON contract (office_id, signed_date, id)",
                "CREATE INDEX ix_perf_contract_balance ON contract (office_id, balance_due_date,"
                    + " id)")));
  }

  private List<Case> lists() {
    LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
    String rare = "\"managingMembershipId\":" + (member + 5);
    String busy = "\"managingMembershipId\":" + (member + 1);
    return List.of(
        new Case("existing.first", null, null, "/api/contracts"),
        slice("created.first", ""),
        slice("created.asc", sort("createdAt,asc")),
        slice("created.middle", "", created(0.5, false)),
        slice("created.middle.back", "", created(0.5, true)),
        slice("signed.desc", sort("signedDate,desc")),
        slice("signed.asc", sort("signedDate,asc")),
        slice("signed.desc.middle", sort("signedDate,desc"), dated(SIGNED, true, 0.5, false)),
        slice("signed.asc.middle", sort("signedDate,asc"), dated(SIGNED, false, 0.5, false)),
        slice("signed.desc.middle.back", sort("signedDate,desc"), dated(SIGNED, true, 0.5, true)),
        slice("signed.desc.tail", sort("signedDate,desc"), dated(SIGNED, true, 1, false)),
        slice("signed.desc.undated", sort("signedDate,desc"), undated(SIGNED, true, false)),
        slice("balance.desc", sort("balanceDueDate,desc")),
        slice("balance.asc", sort("balanceDueDate,asc")),
        slice("balance.asc.middle", sort("balanceDueDate,asc"), dated(BALANCE, false, 0.5, false)),
        slice("balance.asc.tail", sort("balanceDueDate,asc"), dated(BALANCE, false, 1, false)),
        slice("balance.asc.undated", sort("balanceDueDate,asc"), undated(BALANCE, false, false)),
        slice("manager.busy", busy),
        slice("manager.rare", rare),
        slice("manager.rare.signed", rare + "," + sort("signedDate,desc")),
        slice("manager.rare.balance", rare + "," + sort("balanceDueDate,asc")),
        slice(
            "signed.range.created",
            "\"signedFrom\":\""
                + today.minusDays(40)
                + "\",\"signedTo\":\""
                + today.minusDays(33)
                + "\""),
        slice(
            "balance.range.signed",
            "\"balanceDueFrom\":\""
                + today.minusDays(7)
                + "\",\"balanceDueTo\":\""
                + today
                + "\","
                + sort("signedDate,desc")),
        slice("draft.signed", "\"contractStatus\":\"DRAFT\"," + sort("signedDate,desc")),
        slice("excluded.signed", "\"includeExcluded\":true," + sort("signedDate,desc")),
        slice("excluded.balance", "\"includeExcluded\":true," + sort("balanceDueDate,asc")),
        slice("lease.within30", "\"leaseEndWithinDays\":30"),
        slice("lease.within30.balance", "\"leaseEndWithinDays\":30," + sort("balanceDueDate,asc")));
  }

  private List<Case> searches() {
    String common = "\"propertyAddress\":\"번지\"";
    String few = "\"propertyAddress\":\"로 105번지\"";
    String none = "\"propertyAddress\":\"없는 주소\"";
    String party = "\"partyName\":\"가상당사자\"";
    String nobody = "\"partyName\":\"없는 사람\"";
    return List.of(
        new Case("existing.address.none", null, null, "/api/contracts?propertyAddress=없는 주소"),
        new Case("existing.party.none", null, null, "/api/contracts?partyName=없는 사람"),
        slice("address.common", common),
        slice("address.few", few),
        slice("address.none", none),
        slice("address.few.signed", few + "," + sort("signedDate,desc")),
        slice("address.none.balance", none + "," + sort("balanceDueDate,asc")),
        slice("party.common", party),
        slice("party.none", nobody),
        slice("party.common.signed", party + "," + sort("signedDate,desc")),
        slice("party.none.signed", nobody + "," + sort("signedDate,desc")),
        slice("address.party.none", common + "," + nobody),
        slice("manager.address.none", "\"managingMembershipId\":" + (member + 1) + "," + none));
  }

  private static Case slice(String name, String criteria) {
    return slice(name, criteria, null);
  }

  private static Case slice(String name, String criteria, String cursor) {
    return new Case(name, criteria, cursor, "/api/contracts/slice");
  }

  private static String sort(String value) {
    return "\"sort\":\"" + value + "\"";
  }

  private String created(double fraction, boolean before) {
    Map<String, Object> row = pivot("created_at", true, fraction);
    return SliceCursor.encode(
        before,
        new ListSort(ContractSliceSort.CREATED_AT, true),
        ((java.sql.Timestamp) row.get("value")).toInstant(),
        ((Number) row.get("id")).longValue());
  }

  private String dated(String column, boolean descending, double fraction, boolean before) {
    Map<String, Object> row = pivot(column, descending, fraction);
    return SliceCursor.encode(
        before,
        new ListSort("c." + column, descending),
        ((java.sql.Date) row.get("value")).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant(),
        ((Number) row.get("id")).longValue());
  }

  private String undated(String column, boolean descending, boolean before) {
    long id =
        jdbc.queryForObject(
            "SELECT percentile_disc(0.5) WITHIN GROUP (ORDER BY id) FROM contract WHERE office_id ="
                + " ? AND "
                + column
                + " IS NULL",
            Long.class,
            office);
    return SliceCursor.encode(before, new ListSort("c." + column, descending), UNDATED, id);
  }

  private Map<String, Object> pivot(String column, boolean descending, double fraction) {
    long rows =
        jdbc.queryForObject(
            "SELECT count(" + column + ") FROM contract WHERE office_id = ?", Long.class, office);
    return jdbc.queryForMap(
        "SELECT id, "
            + column
            + " AS value FROM contract WHERE office_id = ? AND "
            + column
            + " IS NOT NULL ORDER BY "
            + column
            + (descending ? " DESC" : " ASC")
            + ", id DESC OFFSET ? LIMIT 1",
        office,
        Math.max(0, (long) (rows * fraction) - 6));
  }

  private void measure(String variant, Case one, double limit) throws Exception {
    send(one);
    send(one);
    SqlRecorder.Scenario scenario = SqlRecorder.begin(one.name());
    List<Double> alone = new ArrayList<>();
    long began = System.nanoTime();
    while (alone.size() < ITERATIONS
        && (alone.size() < 5 || System.nanoTime() - began < BUDGET_NANOS)) {
      alone.add(send(one));
    }
    SqlRecorder.end();
    List<Double> together = together(one);
    Collections.sort(alone);
    Collections.sort(together);
    double p95 = percentile(alone, 0.95);
    double loaded = percentile(together, 0.95);
    String verdict = p95 <= limit && loaded <= limit ? "within" : p95 <= limit ? "loaded" : "over";
    print(
        String.format(
            Locale.ROOT,
            "%s %s n=%d p50=%.1f p95=%.1f max=%.1f users%d.n=%d users%d.p50=%.1f users%d.p95=%.1f"
                + " limit=%.0f %s",
            variant,
            one.name(),
            alone.size(),
            percentile(alone, 0.5),
            p95,
            alone.get(alone.size() - 1),
            USERS,
            together.size(),
            USERS,
            percentile(together, 0.5),
            USERS,
            loaded,
            limit,
            verdict));
    StringBuilder plans = new StringBuilder();
    for (SqlRecorder.Stat stat : scenario.byTotalTime()) {
      if (stat.sql.contains("FROM contract c") && SqlRecorder.explainable(stat.sql)) {
        plans.append(stat.sql).append("\n\n");
        SqlRecorder.explain(dataSource, stat).forEach(line -> plans.append(line).append('\n'));
        plans.append("\n\n");
      }
    }
    PerfReport.plan(variant + "." + one.name() + ".txt", plans.toString());
  }

  private List<Double> together(Case one) throws Exception {
    List<Double> samples = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(USERS)) {
      long began = System.nanoTime();
      Callable<List<Double>> work =
          () -> {
            List<Double> mine = new ArrayList<>();
            while (mine.size() < PER_USER
                && (mine.isEmpty() || System.nanoTime() - began < BUDGET_NANOS)) {
              mine.add(send(one));
            }
            return mine;
          };
      for (Future<List<Double>> done : pool.invokeAll(Collections.nCopies(USERS, work))) {
        samples.addAll(done.get());
      }
    }
    return samples;
  }

  private double send(Case one) throws Exception {
    MockHttpServletRequestBuilder request;
    if (one.criteria() == null) {
      String[] parts = one.url().split("\\?", 2);
      request = get(parts[0]).cookie(owner);
      if (parts.length == 2) {
        String[] pair = parts[1].split("=", 2);
        request.param(pair[0], pair[1]);
      }
    } else {
      request =
          post(one.url())
              .cookie(owner, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
              .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
              .contentType(MediaType.APPLICATION_JSON)
              .content(
                  "{\"criteria\":{"
                      + one.criteria()
                      + "}"
                      + (one.cursor() == null ? "" : ",\"cursor\":\"" + one.cursor() + "\"")
                      + "}");
    }
    long start = System.nanoTime();
    MvcResult result = mockMvc.perform(request).andReturn();
    double elapsed = (System.nanoTime() - start) / 1_000_000.0;
    if (result.getResponse().getStatus() != 200) {
      failed(one, result.getResponse().getStatus());
    }
    return elapsed;
  }

  private synchronized void failed(Case one, int status) {
    if (errors++ < 20) {
      print("error " + one.name() + " status=" + status);
    }
  }

  private void administer(String statement) throws SQLException {
    try (var connection = dataSource.getConnection();
        var work = connection.createStatement()) {
      work.execute("SET statement_timeout = 0");
      work.execute(statement);
      work.execute("RESET statement_timeout");
    }
  }

  private static double percentile(List<Double> sorted, double fraction) {
    int index = (int) Math.ceil(fraction * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
  }

  private static long millis(long start) {
    return (System.nanoTime() - start) / 1_000_000;
  }

  private static void print(String line) {
    PerfReport.line("MEASURE " + line);
  }
}
