package com.sairo.be.perf;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

final class MixedOfficeExposure {

  private static final Map<String, String> TABLES =
      new TreeMap<>(
          Map.of(
              "propertyId", "property",
              "customerId", "customer",
              "coordinationId", "visit_coordination",
              "contractId", "contract",
              "taskId", "task",
              "managingMembershipId", "office_membership",
              "managerMembershipId", "office_membership",
              "assigneeMembershipId", "office_membership"));
  private static final String OFFICE = "officeId";
  private static final Pattern NUMBERS =
      Pattern.compile(
          "\"(" + OFFICE + "|" + String.join("|", TABLES.keySet()) + ")\"\\s*:\\s*(\\d+)");

  record Seen(long member, String field, long id) {}

  record Result(long responses, int checked, int foreign, int unknown, int control) {
    boolean passed() {
      return checked > 0 && foreign == 0 && unknown == 0 && control == checked;
    }
  }

  private static final class Route {
    private final LongAdder responses = new LongAdder();
    private final LongAdder withNumbers = new LongAdder();
  }

  private final Set<Seen> seen = ConcurrentHashMap.newKeySet();
  private final Map<String, Route> routes = new ConcurrentHashMap<>();

  void read(long member, String route, byte[] body) {
    Route counts = routes.computeIfAbsent(route, key -> new Route());
    counts.responses.increment();
    Matcher numbers = NUMBERS.matcher(new String(body, StandardCharsets.ISO_8859_1));
    boolean found = false;
    while (numbers.find()) {
      found = true;
      seen.add(new Seen(member, numbers.group(1), Long.parseLong(numbers.group(2))));
    }
    if (found) {
      counts.withNumbers.increment();
    }
  }

  Result verify(JdbcTemplate jdbc) {
    Map<Long, Long> offices =
        offices(jdbc, "office_membership", seen.stream().map(Seen::member).distinct().toList());
    Map<String, Map<Long, Long>> owners = new HashMap<>();
    TABLES.forEach(
        (field, table) ->
            owners.put(
                field,
                offices(
                    jdbc,
                    table,
                    seen.stream()
                        .filter(item -> item.field().equals(field))
                        .map(Seen::id)
                        .distinct()
                        .toList())));
    int foreign = 0;
    int unknown = 0;
    int control = 0;
    for (Seen item : seen) {
      Long owner =
          item.field().equals(OFFICE)
              ? Long.valueOf(item.id())
              : owners.get(item.field()).get(item.id());
      if (owner == null) {
        unknown++;
        continue;
      }
      long mine = offices.get(item.member());
      foreign += owner == mine ? 0 : 1;
      control += owner == mine + 1 ? 0 : 1;
    }
    long responses = routes.values().stream().mapToLong(route -> route.responses.sum()).sum();
    var result = new Result(responses, seen.size(), foreign, unknown, control);
    report(result);
    return result;
  }

  private void report(Result result) {
    var rows = new StringBuilder("route,responses,responses_with_numbers\n");
    new TreeMap<>(routes)
        .forEach(
            (route, counts) ->
                rows.append(route)
                    .append(',')
                    .append(counts.responses.sum())
                    .append(',')
                    .append(counts.withNumbers.sum())
                    .append('\n'));
    PerfReport.write("mixed-office-exposure-routes.csv", rows.toString());
    PerfReport.write(
        "mixed-office-exposure.csv",
        "responses,checked_numbers,other_office,unknown,control_detected\n"
            + result.responses()
            + ","
            + result.checked()
            + ","
            + result.foreign()
            + ","
            + result.unknown()
            + ","
            + result.control()
            + "\n");
    PerfReport.line(
        String.format(
            "- 교차 노출: 성공 응답 %,d개에서 겹치지 않는 번호 %,d개를 대조, 다른 사무소 %d개, 찾지 못한 번호 %d개, %s",
            result.responses(),
            result.checked(),
            result.foreign(),
            result.unknown(),
            result.passed() ? "통과" : "실패"));
  }

  private static Map<Long, Long> offices(JdbcTemplate jdbc, String table, List<Long> ids) {
    Map<Long, Long> offices = new HashMap<>();
    jdbc.query(
        "SELECT id, office_id FROM " + table + " WHERE id = ANY (?)",
        rs -> {
          offices.put(rs.getLong(1), rs.getLong(2));
        },
        (Object) ids.toArray(Long[]::new));
    return offices;
  }
}
