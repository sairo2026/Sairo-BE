package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sun.management.GarbageCollectionNotificationInfo;
import jakarta.servlet.http.Cookie;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = "sairo.migration.import-executor=async")
@Tag("perf")
@EnabledIfEnvironmentVariable(named = "PERF_DIRECT", matches = "true")
class DirectImportHeapIntegrationTest extends ImportIntegrationTestBase {

  private static final int BALLAST_MB = setting("PERF_DIRECT_BALLAST_MB", 0);
  private static final int UPLOADERS = setting("PERF_DIRECT_UPLOADERS", 0);
  private static final int ROUNDS = 6;
  private static final int VIEWED = 6;
  private static final int MIB = 1024 * 1024;
  private static final Map<String, MemoryType> POOLS =
      ManagementFactory.getMemoryPoolMXBeans().stream()
          .collect(Collectors.toMap(pool -> pool.getName(), pool -> pool.getType()));

  @TempDir private Path directory;
  private final List<byte[]> ballast = new ArrayList<>();
  private final List<String> latencies = new ArrayList<>();
  private final AtomicLong previews = new AtomicLong();
  private final AtomicLong busyPreviews = new AtomicLong();
  private final AtomicLong slowestPreview = new AtomicLong();
  private final AtomicLong uploads = new AtomicLong();

  @TestConfiguration(proxyBeanMethods = false)
  static class DiskStorageConfiguration {

    @Bean
    @Primary
    ObjectStorage diskStorage() throws IOException {
      return new DiskStorage(Files.createTempDirectory("sairo-heap-"));
    }
  }

  private static int setting(String name, int fallback) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
  }

  private record DiskStorage(Path root) implements ObjectStorage {

    private Path path(String key) {
      return root.resolve(key.replace('/', '_'));
    }

    @Override
    public void put(String key, byte[] content, String contentType) {
      try {
        Files.write(path(key), content);
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
    }

    @Override
    public Optional<byte[]> find(String key) {
      try {
        return Files.exists(path(key))
            ? Optional.of(Files.readAllBytes(path(key)))
            : Optional.empty();
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
    }

    @Override
    public URI issueDownloadUrl(String key, Duration timeToLive) {
      throw new UnsupportedOperationException();
    }

    public URI issueNoStoreDownloadUrl(String key, Duration timeToLive) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void delete(String key) {
      try {
        Files.deleteIfExists(path(key));
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
    }
  }

  private static final class HeapWatch implements AutoCloseable {
    private final AtomicLong peak = new AtomicLong();
    private final AtomicLong peakAfterCollection = new AtomicLong();
    private final AtomicLong collections = new AtomicLong();
    private final AtomicLong collectionMillis = new AtomicLong();
    private final AtomicLong longestPause = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final NotificationListener listener =
        (notification, handback) -> collected(notification.getUserData());
    private final Thread sampler = new Thread(this::sample, "heap-watch");

    private final boolean live;

    private HeapWatch(boolean live) {
      this.live = live;
      for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
        ((NotificationEmitter) collector).addNotificationListener(listener, null, null);
      }
      sampler.setDaemon(true);
      sampler.start();
    }

    private void collected(Object data) {
      var info = GarbageCollectionNotificationInfo.from((CompositeData) data).getGcInfo();
      longestPause.accumulateAndGet(info.getDuration(), Math::max);
      long used =
          info.getMemoryUsageAfterGc().entrySet().stream()
              .filter(pool -> POOLS.get(pool.getKey()) == MemoryType.HEAP)
              .mapToLong(pool -> pool.getValue().getUsed())
              .sum();
      peakAfterCollection.accumulateAndGet(used, Math::max);
      collections.incrementAndGet();
      collectionMillis.addAndGet(info.getDuration());
    }

    private void sample() {
      while (running.get()) {
        if (live) {
          System.gc();
        }
        peak.accumulateAndGet(used(), Math::max);
        try {
          Thread.sleep(live ? 1 : 10);
        } catch (InterruptedException exception) {
          return;
        }
      }
    }

    private static long used() {
      return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    @Override
    public void close() throws Exception {
      running.set(false);
      sampler.join();
      for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
        ((NotificationEmitter) collector).removeNotificationListener(listener);
      }
    }
  }

  private <T> T measured(String name, Callable<T> work) throws Exception {
    return measured(name, false, work);
  }

  private <T> T measured(String name, boolean live, Callable<T> work) throws Exception {
    System.gc();
    long before = HeapWatch.used();
    long started = System.nanoTime();
    try (var watch = new HeapWatch(live)) {
      T result = work.call();
      long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
      PerfReport.line(
          "| %s | %,d | %d | %d | %d | %d | %,d | %,d |"
              .formatted(
                  name,
                  millis,
                  before / MIB,
                  watch.peak.get() / MIB,
                  watch.peakAfterCollection.get() / MIB,
                  watch.collections.get(),
                  watch.collectionMillis.get(),
                  watch.longestPause.get()));
      return result;
    }
  }

  private Path csv(String fileName, long limit, int rowBytes) throws IOException {
    Path file = directory.resolve(fileName);
    long written = 0;
    String memo = "가".repeat((int) Math.max(0, (rowBytes - 100) / 3 + 1));
    try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(file))) {
      byte[] line = (CUSTOMER_HEADER + "\n").getBytes(StandardCharsets.UTF_8);
      for (int row = 1; written + line.length <= limit; row++) {
        output.write(line);
        written += line.length;
        line =
            "C-%d,합성고객%d,,c%d@example.invalid,합성 메모 %d 방 두 개와 주차를 원함%s\n"
                .formatted(row, row, row, row, memo)
                .getBytes(StandardCharsets.UTF_8);
      }
    }
    return file;
  }

  private static void entry(ZipOutputStream zip, String name, Iterable<String> chunks)
      throws IOException {
    zip.putNextEntry(new ZipEntry(name));
    for (String chunk : chunks) {
      byte[] bytes = chunk.getBytes(StandardCharsets.UTF_8);
      zip.write(bytes);
    }
    zip.closeEntry();
  }

  private static String hangul(Random random, int length, int letters) {
    StringBuilder text = new StringBuilder(length);
    for (int index = 0; index < length; index++) {
      text.append((char) ('가' + random.nextInt(letters)));
    }
    return text.toString();
  }

  private static String sheetRow(int row, int strings) {
    StringBuilder text = new StringBuilder("<row r=\"").append(row).append("\">");
    for (int column = 0; column < 5; column++) {
      if (row > 1 && (column == 2 || column == 3)) {
        continue;
      }
      char name = (char) ('A' + column);
      boolean number = column == 0 && row > 1;
      text.append("<c r=\"").append(name).append(row);
      text.append(number ? "\"><v>" : "\" t=\"s\"><v>");
      text.append(
          number ? row : row == 1 ? column : 5 + (int) ((row * 4L + column) % (strings - 5)));
      text.append("</v></c>");
    }
    return text.append("</row>").toString();
  }

  private Path workbook(String fileName, int rows, int strings, int letters) throws IOException {
    Path file = directory.resolve(fileName);
    String head = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
    String spread = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    String relations = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    String packaged = "http://schemas.openxmlformats.org/package/2006/";
    String type = "application/vnd.openxmlformats-officedocument.spreadsheetml.";
    Random random = new Random(20270102);
    String[] header = CUSTOMER_HEADER.split(",");
    try (var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
      entry(
          zip,
          "[Content_Types].xml",
          List.of(
              head,
              "<Types xmlns=\"" + packaged + "content-types\">",
              "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package"
                  + ".relationships+xml\"/>",
              "<Default Extension=\"png\" ContentType=\"image/png\"/>",
              "<Override PartName=\"/xl/workbook.xml\" ContentType=\""
                  + type
                  + "sheet.main+xml\"/>",
              "<Override PartName=\"/xl/styles.xml\" ContentType=\"" + type + "styles+xml\"/>",
              "<Override PartName=\"/xl/sharedStrings.xml\" ContentType=\""
                  + type
                  + "sharedStrings+xml\"/>",
              "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\""
                  + type
                  + "worksheet+xml\"/></Types>"));
      entry(
          zip,
          "_rels/.rels",
          List.of(
              head,
              "<Relationships xmlns=\"" + packaged + "relationships\">",
              "<Relationship Id=\"rId1\" Type=\"" + relations + "/officeDocument\"",
              " Target=\"xl/workbook.xml\"/></Relationships>"));
      entry(
          zip,
          "xl/_rels/workbook.xml.rels",
          List.of(
              head,
              "<Relationships xmlns=\"" + packaged + "relationships\">",
              "<Relationship Id=\"rId1\" Type=\"" + relations + "/worksheet\"",
              " Target=\"worksheets/sheet1.xml\"/>",
              "<Relationship Id=\"rId2\" Type=\"" + relations + "/sharedStrings\"",
              " Target=\"sharedStrings.xml\"/>",
              "<Relationship Id=\"rId3\" Type=\"" + relations + "/styles\"",
              " Target=\"styles.xml\"/></Relationships>"));
      entry(
          zip,
          "xl/workbook.xml",
          List.of(
              head,
              "<workbook xmlns=\"" + spread + "\" xmlns:r=\"" + relations + "\"><sheets>",
              "<sheet name=\"고객\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"));
      entry(zip, "xl/styles.xml", List.of(head, "<styleSheet xmlns=\"" + spread + "\"/>"));
      entry(
          zip,
          "xl/sharedStrings.xml",
          () ->
              IntStream.rangeClosed(-1, strings)
                  .mapToObj(
                      index ->
                          index == -1
                              ? head + "<sst xmlns=\"" + spread + "\">"
                              : index == strings
                                  ? "</sst>"
                                  : "<si><t>"
                                      + (index < 5 ? header[index] : hangul(random, 40, letters))
                                      + "</t></si>")
                  .iterator());
      entry(
          zip,
          "xl/worksheets/sheet1.xml",
          () ->
              IntStream.rangeClosed(0, rows + 2)
                  .mapToObj(
                      row ->
                          row == 0
                              ? head + "<worksheet xmlns=\"" + spread + "\"><sheetData>"
                              : row == rows + 2
                                  ? "</sheetData></worksheet>"
                                  : sheetRow(row, strings))
                  .iterator());
    }
    return file;
  }

  private static Void all(List<Callable<Void>> jobs) throws Exception {
    ExecutorService workers = Executors.newFixedThreadPool(jobs.size());
    try {
      List<Future<Void>> results = workers.invokeAll(jobs, 20, TimeUnit.MINUTES);
      for (Future<Void> result : results) {
        result.get();
      }
      return null;
    } finally {
      workers.shutdownNow();
    }
  }

  private void preview(Cookie cookie, long batchId) throws Exception {
    long started = System.nanoTime();
    int answer =
        mockMvc
            .perform(authedGet("/api/import-batches/" + batchId + "/preview", cookie))
            .andReturn()
            .getResponse()
            .getStatus();
    slowestPreview.accumulateAndGet(
        Duration.ofNanos(System.nanoTime() - started).toMillis(), Math::max);
    assertThat(answer).isIn(200, 429);
    (answer == 200 ? previews : busyPreviews).incrementAndGet();
  }

  private static long allocated() {
    return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean())
        .getTotalThreadAllocatedBytes();
  }

  private void alone(String name, boolean live, Callable<Void> work) throws Exception {
    System.gc();
    long used = HeapWatch.used();
    long before = allocated();
    long started = System.nanoTime();
    long peak;
    try (var watch = new HeapWatch(live)) {
      work.call();
      peak = live ? watch.peakAfterCollection.get() : watch.peak.get();
    }
    long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
    long created = allocated() - before;
    System.gc();
    PerfReport.line(
        "| %s | %s | %,d | %d | %d | %d |"
            .formatted(
                name,
                live ? "살아 있는 양" : "할당한 양",
                millis,
                live ? 0 : created / MIB,
                live ? (peak - used) / MIB : 0,
                (HeapWatch.used() - used) / MIB));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "PERF_DIRECT_ALONE", matches = "true")
  void 한_건씩_쓰는_메모리를_잰다() throws Exception {
    PerfReport.section("4MB 파일 한 건씩");
    PerfReport.line("| 작업 | 잰 것 | 시간(ms) | 할당 MB | 늘어난 최고 MB | 끝난 뒤 남은 MB |");
    PerfReport.line("|---|---|---|---|---|---|");
    Path sheet = workbook("alone.xlsx", 9_990, 39_000, 11_172);
    Path text = csv("alone.csv", 3_900_000L, 398);
    for (boolean live : List.of(false, false, true, true)) {
      for (Path file : List.of(sheet, text)) {
        String name = file.getFileName().toString();
        byte[] content = Files.readAllBytes(file);
        Cookie office = cookieOf(newStaff(OfficeMembershipRole.OWNER));
        long[] batch = new long[1];
        alone(
            "올리기 " + name,
            live,
            () -> {
              batch[0] = uploadBatch(office, name, content, "CUSTOMER");
              return null;
            });
        confirmMapping(office, batch[0], CUSTOMER_MAPPING);
        alone(
            "미리보기 " + name,
            live,
            () -> {
              preview(office, batch[0]);
              return null;
            });
        alone(
            "실행 " + name,
            live,
            () -> {
              executeBatch(office, batch[0]);
              while ("EXECUTING".equals(batchStatus(batch[0]))) {
                Thread.sleep(50);
              }
              return null;
            });
      }
    }
  }

  @Test
  @DisabledIfEnvironmentVariable(named = "PERF_DIRECT_ALONE", matches = "true")
  void 한_번에_올린_4MB_파일의_올리기와_미리보기와_실행이_겹쳐도_힙이_모자라지_않는다() throws Exception {
    for (int held = 0; held < BALLAST_MB * 64; held++) {
      ballast.add(new byte[MIB / 64 - 16]);
    }
    PerfReport.section("한 번에 올린 4MB 파일의 힙");
    PerfReport.line(
        "- 최대 힙 %dMB, 잡아 둔 양 %dMB, 미리보기 자리 %s, 올리기 %d건, 미리보기 2건, 실행 2건."
            .formatted(
                Runtime.getRuntime().maxMemory() / MIB,
                BALLAST_MB,
                System.getenv("SAIRO_MIGRATION_PREVIEW_SLOTS"),
                UPLOADERS));
    Cookie busy = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    List<Cookie> runners = new ArrayList<>();
    for (int round = 0; round < ROUNDS; round++) {
      runners.add(cookieOf(newStaff(OfficeMembershipRole.OWNER)));
    }
    List<Path> files = new ArrayList<>();
    List<Long> batches = new ArrayList<>();
    for (int index = 0; index < ROUNDS * 2 + VIEWED; index++) {
      Path file =
          index % 2 == 0
              ? workbook("direct" + index + ".xlsx", 9_990, 39_000, 11_172 - index)
              : csv("direct" + index + ".csv", 3_900_000L, 395 + 3 * index);
      files.add(file);
      assertThat(Files.size(file)).isBetween(3_000_000L, 4L * MIB);
      Cookie office = index < ROUNDS * 2 ? runners.get(index / 2) : busy;
      batches.add(
          uploadBatch(office, file.getFileName().toString(), Files.readAllBytes(file), "CUSTOMER"));
      confirmMapping(office, batches.getLast(), CUSTOMER_MAPPING);
    }
    PerfReport.line(
        "- XLSX %,d바이트, CSV %,d바이트.".formatted(Files.size(files.get(0)), Files.size(files.get(1))));
    PerfReport.line("");
    PerfReport.line(
        "| 작업 | 시간(ms) | 시작 전 MB | 최고 MB | 수거 뒤 최고 MB | 수거 횟수 | 수거 시간(ms) | 가장 긴 멈춤(ms) |");
    PerfReport.line("|---|---|---|---|---|---|---|---|");
    for (int round = 0; round < ROUNDS; round++) {
      List<Long> running = batches.subList(round * 2, round * 2 + 2);
      List<Long> viewed = batches.subList(ROUNDS * 2, batches.size());
      Cookie runner = runners.get(round);
      String name = "%d번째".formatted(round + 1);
      latency(
          name, busy, () -> measured(name, () -> overlap(busy, runner, running, viewed, files)));
    }
    PerfReport.line("");
    PerfReport.line(
        "- 그동안 끝난 미리보기 %d건, 자리가 없어 거절된 미리보기 %d건, 가장 오래 걸린 미리보기 %,dms, 올리기 %d건."
            .formatted(previews.get(), busyPreviews.get(), slowestPreview.get(), uploads.get()));
    for (int index = 0; index < ROUNDS * 2; index++) {
      PerfReport.line(
          "- 실행 %d: %s, 저장한 줄 %d."
              .formatted(
                  index + 1,
                  batchStatus(batches.get(index)),
                  jdbcTemplate.queryForObject(
                      "SELECT count(*) FROM import_row_result WHERE batch_id = ?"
                          + " AND result = 'SUCCEEDED'",
                      Long.class,
                      batches.get(index))));
    }
    assertThat(ballast).hasSize(BALLAST_MB * 64);
  }

  private Void overlap(
      Cookie busy, Cookie runner, List<Long> running, List<Long> viewed, List<Path> files)
      throws Exception {
    AtomicBoolean working = new AtomicBoolean(true);
    long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    List<Callable<Void>> jobs = new ArrayList<>();
    for (long batchId : running) {
      executeBatch(runner, batchId);
    }
    jobs.add(
        () -> {
          try {
            for (long batchId : running) {
              while ("EXECUTING".equals(batchStatus(batchId))) {
                Thread.sleep(200);
              }
            }
            while (System.nanoTime() < until) {
              Thread.sleep(200);
            }
            return null;
          } finally {
            working.set(false);
          }
        });
    for (int viewer = 0; viewer < 2; viewer++) {
      int first = viewer;
      jobs.add(
          () -> {
            for (int turn = first; working.get(); turn += 2) {
              preview(busy, viewed.get(turn % viewed.size()));
            }
            return null;
          });
    }
    for (int uploader = 0; uploader < UPLOADERS; uploader++) {
      Path file = files.get(uploader);
      jobs.add(
          () -> {
            byte[] content = Files.readAllBytes(file);
            while (working.get()) {
              uploadBatch(
                  cookieOf(newStaff(OfficeMembershipRole.OWNER)),
                  file.getFileName().toString(),
                  content,
                  "CUSTOMER");
              uploads.incrementAndGet();
            }
            return null;
          });
    }
    jobs.add(
        () -> {
          while (working.get()) {
            PerfReport.line(
                "- 진행: 실행 %s에서 저장한 줄 %d, 끝난 올리기 %d건, 끝난 미리보기 %d건."
                    .formatted(
                        running,
                        jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM import_row_result WHERE batch_id IN (?, ?)"
                                + " AND result = 'SUCCEEDED'",
                            Long.class,
                            running.get(0),
                            running.get(1)),
                        uploads.get(),
                        previews.get()));
            Thread.sleep(3_000);
          }
          return null;
        });
    for (String path : List.of("/actuator/health", "/api/customers")) {
      jobs.add(
          () -> {
            Path answers = Path.of("/tmp/answers.txt");
            while (working.get()) {
              long asked = ManagementFactory.getRuntimeMXBean().getUptime();
              int answer =
                  mockMvc.perform(authedGet(path, busy)).andReturn().getResponse().getStatus();
              long answered = ManagementFactory.getRuntimeMXBean().getUptime();
              Files.writeString(
                  answers,
                  "%d %d %d %s%n".formatted(asked, answered - asked, answer, path),
                  StandardOpenOption.CREATE,
                  StandardOpenOption.APPEND);
              Thread.sleep(200);
            }
            return null;
          });
    }
    return all(jobs);
  }

  @AfterEach
  void reportLatencies() {
    PerfReport.line("");
    PerfReport.line("| 다른 요청(고객 목록)의 응답 | 표본 | p50(ms) | p95(ms) | 최대(ms) |");
    PerfReport.line("|---|---|---|---|---|");
    latencies.forEach(PerfReport::line);
  }

  private interface Work {
    void run() throws Exception;
  }

  private void latency(String name, Cookie cookie, Work work) throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    List<Long> samples = new ArrayList<>();
    try (ExecutorService prober = Executors.newSingleThreadExecutor()) {
      Future<Void> probe =
          prober.submit(
              () -> {
                while (running.get()) {
                  long started = System.nanoTime();
                  mockMvc.perform(authedGet("/api/customers", cookie)).andExpect(status().isOk());
                  samples.add(Duration.ofNanos(System.nanoTime() - started).toMillis());
                  Thread.sleep(50);
                }
                return null;
              });
      try {
        work.run();
      } finally {
        running.set(false);
      }
      probe.get(1, TimeUnit.MINUTES);
    }
    samples.sort(null);
    latencies.add(
        "| %s | %d | %d | %d | %d |"
            .formatted(
                name,
                samples.size(),
                samples.get(samples.size() / 2),
                samples.get(samples.size() * 95 / 100),
                samples.getLast()));
  }
}
