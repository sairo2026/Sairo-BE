package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.RequestBuilder;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class PropertyImpactIntegrationTest extends ImportIntegrationTestBase {

  private static final int ROWS = 10_000;
  private static final int PRESEED = Integer.parseInt(System.getenv("IMPACT_PRESEED"));
  private static final Path REPORT = Path.of("build/impact.txt");

  @Autowired private PostgreSQLContainer postgres;
  private final AtomicInteger sequence = new AtomicInteger();
  private final List<Cookie> stacked = new ArrayList<>();
  private final List<Long> offices = new ArrayList<>();
  private Cookie other;
  private long otherManager;

  private record Probe(String name, long millis, boolean failed) {}

  @Test
  void 매물을_가져오는_동안_다른_사무소의_조회와_저장이_얼마나_느려지는지_잰다() throws Exception {
    print(
        "계획 방식 %s, 미리 쌓은 매물 %d, 공유 버퍼 %s"
            .formatted(
                jdbcTemplate.queryForObject("SHOW plan_cache_mode", String.class),
                PRESEED,
                jdbcTemplate.queryForObject("SHOW shared_buffers", String.class)));
    TestData.Staff neighbour = newStaff(OfficeMembershipRole.OWNER);
    other = cookieOf(neighbour);
    otherManager = neighbour.membership().getId();
    importFile(other, 0, 150);
    String[] customers =
        IntStream.range(0, 426)
            .mapToObj(i -> "C-%d,이웃고객%d,010-7000-%04d,n%d@example.invalid,메모".formatted(i, i, i, i))
            .toArray(String[]::new);
    long batch = uploadBatch(other, "고객.csv", customerCsv(customers), "CUSTOMER");
    confirmMapping(other, batch, CUSTOMER_MAPPING);
    executeBatch(other, batch);
    Cookie first = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    print("첫 1만 줄 %d ms".formatted(importFile(first, 0, ROWS)));
    preseed();
    assertThat(probe("예열", () -> Thread.sleep(10_000))).isZero();
    assertThat(probe("쉬는 동안", () -> Thread.sleep(60_000))).isZero();
    probe("같은 사무소에 쌓인 매물 가져오기 2개", () -> importTogether(stacked));
    for (int connections : new int[] {2, 4}) {
      long[] before = detailIndex();
      probe("느린 주소 조회 연결 " + connections + "개", () -> lookUpSlowly(connections));
      assertThat(detailIndex()[0]).isGreaterThan(before[0]);
    }
    probe("끝난 뒤", () -> Thread.sleep(30_000));
  }

  private void lookUpSlowly(int connections) throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    long started = System.nanoTime();
    try (ExecutorService pool = Executors.newFixedThreadPool(connections)) {
      List<CompletableFuture<Void>> running =
          IntStream.range(0, connections)
              .mapToObj(
                  i ->
                      CompletableFuture.runAsync(
                          () -> lookUpFor(60, offices.get(i % offices.size()), i, lookups), pool))
              .toList();
      running.forEach(CompletableFuture::join);
    }
    print(
        "  연결 %d개가 주소 조회 %d회, 연결마다 한 번에 평균 %.1f ms"
            .formatted(
                connections,
                lookups.get(),
                (System.nanoTime() - started) / 1e6 * connections / lookups.get()));
  }

  private void lookUpFor(int seconds, long office, int seed, AtomicInteger lookups) {
    try (Connection connection =
        DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      JdbcClient client = JdbcClient.create(new SingleConnectionDataSource(connection, true));
      client.sql("SET plan_cache_mode = 'force_custom_plan'").update();
      client.sql("SET cpu_tuple_cost = 100").update();
      PropertyReadRepository repository = new PropertyReadRepository(client);
      if (seed == 0) {
        client
            .sql(
                "EXPLAIN (ANALYZE, BUFFERS) SELECT p.id, p.address, p.address_detail, c.name,"
                    + " p.registration_stage FROM property p JOIN property_category c"
                    + " ON c.id = p.category_id WHERE p.office_id = "
                    + office
                    + " AND p.deleted_at IS NULL"
                    + " AND lower(regexp_replace(coalesce(p.address, ''), '\\s+', '', 'g'))"
                    + " = '합성시시험구견본로77'"
                    + " AND lower(regexp_replace(coalesce(p.address_detail, ''), '\\s+', '', 'g'))"
                    + " = '102동117호' ORDER BY p.id")
            .query(String.class)
            .list()
            .forEach(line -> print("  " + line.replaceAll("office_id = \\d+", "office_id = N")));
      }
      Random random = new Random(seed);
      long until = System.nanoTime() + seconds * 1_000_000_000L;
      while (System.nanoTime() < until) {
        int unit = random.nextInt(200);
        assertThat(
                repository.findDuplicates(
                    office,
                    "합성시 시험구 견본로 " + (random.nextInt(PRESEED / 2 / 200 - 1) + 52),
                    "%d동 %d호".formatted(unit / 50 + 101, unit % 50 + 101),
                    null,
                    true))
            .isNotEmpty();
        lookups.incrementAndGet();
      }
    } catch (SQLException exception) {
      throw new IllegalStateException(exception);
    }
  }

  private void preseed() {
    List<String> columns =
        jdbcTemplate.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = 'public'"
                + " AND table_name = 'property' AND column_name <> 'id'"
                + " AND is_generated = 'NEVER' ORDER BY ordinal_position",
            String.class);
    String names = String.join(", ", columns);
    String values =
        columns.stream()
            .map(
                name ->
                    switch (name) {
                      case "office_id", "managing_membership_id" -> "CAST(? AS bigint)";
                      case "address" ->
                          "'합성시 시험구 견본로 '"
                              + " || (CAST(substring(p.address from '[0-9]+$') AS integer)"
                              + " + CAST(? AS integer))";
                      default -> "p." + name;
                    })
            .collect(Collectors.joining(", "));
    long started = System.nanoTime();
    List<Map<String, Object>> indexes =
        jdbcTemplate.queryForList(
            "SELECT i.indexrelid::regclass::text AS name, pg_get_indexdef(i.indexrelid) AS body"
                + " FROM pg_index i WHERE i.indrelid IN ('property'::regclass,"
                + " 'property_exact_search_row'::regclass) AND NOT i.indisunique"
                + " AND NOT EXISTS (SELECT FROM pg_constraint c WHERE c.conindid = i.indexrelid)");
    Long office =
        jdbcTemplate.queryForObject(
            "SELECT office_id FROM property GROUP BY office_id ORDER BY count(*) DESC LIMIT 1",
            Long.class);
    Long last = jdbcTemplate.queryForObject("SELECT max(id) FROM property", Long.class);
    indexes.forEach(index -> jdbcTemplate.execute("DROP INDEX " + index.get("name")));
    int copied = 0;
    List<String> changed =
        columns.stream()
            .filter(List.of("office_id", "managing_membership_id", "address")::contains)
            .toList();
    for (int o = 0; o < 2; o++) {
      TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
      stacked.add(cookieOf(owner));
      offices.add(owner.office().getId());
      for (int g = 1; g <= PRESEED / 2 / ROWS; g++) {
        Map<String, Object> given =
            Map.of(
                "office_id", owner.office().getId(),
                "managing_membership_id", owner.membership().getId(),
                "address", 50 * g);
        List<Object> arguments = new ArrayList<>(changed.stream().map(given::get).toList());
        arguments.add(office);
        arguments.add(last);
        copied +=
            jdbcTemplate.update(
                "INSERT INTO property ("
                    + names
                    + ") SELECT "
                    + values
                    + " FROM property p WHERE p.name LIKE '합성매물%' AND p.office_id = ?"
                    + " AND p.id <= ?",
                arguments.toArray());
      }
    }
    print("매물 넣기 %d초".formatted((System.nanoTime() - started) / 1_000_000_000));
    indexes.forEach(index -> jdbcTemplate.execute((String) index.get("body")));
    print(
        "색인 %d개 다시 만들기까지 %d초"
            .formatted(indexes.size(), (System.nanoTime() - started) / 1_000_000_000));
    assertThat(copied).isEqualTo(PRESEED);
    jdbcTemplate.execute("VACUUM ANALYZE");
    print("매물 %d건 미리 쌓기 %d초".formatted(copied, (System.nanoTime() - started) / 1_000_000_000));
  }

  private void importTogether(List<Cookie> owners) throws Exception {
    try (ExecutorService pool = Executors.newFixedThreadPool(owners.size())) {
      List<CompletableFuture<Long>> running =
          owners.stream()
              .map(
                  owner ->
                      CompletableFuture.supplyAsync(
                          () -> {
                            try {
                              return importFile(owner, 0, ROWS);
                            } catch (Exception exception) {
                              throw new IllegalStateException(exception);
                            }
                          },
                          pool))
              .toList();
      for (CompletableFuture<Long> file : running) {
        print("  1만 줄 %d ms".formatted(file.join()));
      }
    }
  }

  private long importFile(Cookie cookie, int from, int rows) throws Exception {
    String[] data =
        IntStream.rangeClosed(from + 1, from + rows)
            .mapToObj(
                row ->
                    "P-%d,합성매물%d,합성시 시험구 견본로 %d,%d동 %d호,24.5,10,2027-03-01,공실"
                        .formatted(row, row, row / 200 + 1, row / 50 % 4 + 101, row % 50 + 101))
            .toArray(String[]::new);
    long batch = uploadBatch(cookie, "매물.csv", propertyCsv(data), "PROPERTY");
    confirmMapping(cookie, batch, PROPERTY_MAPPING);
    long started = System.nanoTime();
    executeBatch(cookie, batch);
    long millis = (System.nanoTime() - started) / 1_000_000;
    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    return millis;
  }

  private interface Work {
    void run() throws Exception;
  }

  private long probe(String phase, Work work) throws Exception {
    AtomicBoolean stop = new AtomicBoolean();
    List<Probe> samples = Collections.synchronizedList(new ArrayList<>());
    List<Thread> users = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      Thread user = new Thread(() -> visit(samples, stop));
      user.start();
      users.add(user);
    }
    long[] index = detailIndex();
    long blocks = blocksRead();
    String disk = diskRead();
    long dbCpu = databaseCpu();
    long appCpu = applicationCpu();
    long started = System.nanoTime();
    try {
      work.run();
    } finally {
      stop.set(true);
    }
    double seconds = (System.nanoTime() - started) / 1e9;
    double db = (databaseCpu() - dbCpu) / 1e6 / seconds;
    double app = (applicationCpu() - appCpu) / 1e9 / seconds;
    for (Thread user : users) {
      user.join();
    }
    print(
        "== %s: %.0f초, DB CPU %.2f개 사용(한도 2개), 서버 CPU %.2f개 사용".formatted(phase, seconds, db, app));
    Thread.sleep(2_000);
    long[] indexAfter = detailIndex();
    print(
        "  상세 주소 글자 색인 %d회 %d항목, 공유 버퍼 밖에서 읽은 양 %d MB, 디스크 %s -> %s"
            .formatted(
                indexAfter[0] - index[0],
                indexAfter[1] - index[1],
                (blocksRead() - blocks) * 8 / 1024,
                disk,
                diskRead()));
    Map<String, List<Probe>> byName =
        samples.stream()
            .collect(Collectors.groupingBy(Probe::name, TreeMap::new, Collectors.toList()));
    byName.forEach(
        (name, found) -> {
          long[] sorted = found.stream().mapToLong(Probe::millis).sorted().toArray();
          long failed = found.stream().filter(Probe::failed).count();
          print(
              "  %-22s %5d회 p50 %5d p95 %5d p99 %5d 최대 %5d ms, 오류 %d"
                  .formatted(
                      name,
                      sorted.length,
                      sorted[sorted.length / 2],
                      sorted[(int) (sorted.length * 0.95)],
                      sorted[(int) (sorted.length * 0.99)],
                      sorted[sorted.length - 1],
                      failed));
        });
    return samples.stream().filter(Probe::failed).count();
  }

  private void visit(List<Probe> samples, AtomicBoolean stop) {
    try {
      while (!stop.get()) {
        sample(samples, "매물 목록", authedGet("/api/properties?size=25", other));
        sample(
            samples,
            "매물 검색",
            authedGet("/api/properties?size=25", other).param("keyword", "합성매물1"));
        sample(samples, "고객 목록", authedGet("/api/customers?size=25", other));
        sample(
            samples, "고객 검색", authedGet("/api/customers?size=25", other).param("keyword", "이웃고객1"));
        int number = sequence.incrementAndGet();
        sample(
            samples,
            "고객 저장",
            jsonPostAs(
                "/api/customers",
                ("{\"isCorporation\":false,\"name\":\"새고객%d\",\"managingMembershipId\":%d,"
                        + "\"dataSource\":\"방문상담\",\"processingBasis\":\"CONSENT\","
                        + "\"dataPurpose\":\"매물 상담\",\"retentionUntil\":\"2030-01-01\","
                        + "\"phone\":\"010-%04d-%04d\"}")
                    .formatted(number, otherManager, 1000 + number / 10_000, number % 10_000),
                other));
        Thread.sleep(200);
      }
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private void sample(List<Probe> samples, String name, RequestBuilder request) throws Exception {
    long started = System.nanoTime();
    var response = mockMvc.perform(request).andReturn().getResponse();
    long millis = (System.nanoTime() - started) / 1_000_000;
    boolean answered =
        name.endsWith("저장")
            ? response.getStatus() < 300
            : response.getStatus() == 200
                && response.getContentAsString(StandardCharsets.UTF_8).contains("\"items\":[{");
    samples.add(new Probe(name, millis, !answered));
  }

  private long[] detailIndex() {
    return jdbcTemplate.queryForObject(
        "SELECT idx_scan, idx_tup_read FROM pg_stat_user_indexes"
            + " WHERE indexrelname = 'ix_property_address_detail_key_trgm'",
        (rs, row) -> new long[] {rs.getLong(1), rs.getLong(2)});
  }

  private long blocksRead() {
    return jdbcTemplate.queryForObject(
        "SELECT blks_read FROM pg_stat_database WHERE datname = current_database()", Long.class);
  }

  private String diskRead() throws Exception {
    return postgres
        .execInContainer("cat", "/sys/fs/cgroup/io.stat")
        .getStdout()
        .lines()
        .flatMap(line -> java.util.Arrays.stream(line.split(" ")))
        .filter(part -> part.startsWith("rbytes") || part.startsWith("rios"))
        .collect(Collectors.joining(" ", "[", "]"));
  }

  private long databaseCpu() throws Exception {
    return postgres
        .execInContainer("cat", "/sys/fs/cgroup/cpu.stat")
        .getStdout()
        .lines()
        .filter(line -> line.startsWith("usage_usec"))
        .mapToLong(line -> Long.parseLong(line.split(" ")[1]))
        .findFirst()
        .orElseThrow();
  }

  private static long applicationCpu() {
    return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
        .getProcessCpuTime();
  }

  private static synchronized void print(String line) {
    try {
      Files.writeString(REPORT, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }
}
