package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sun.management.GarbageCollectionNotificationInfo;
import jakarta.servlet.http.Cookie;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(
    properties = {
      "sairo.migration.import-executor=async",
      "sairo.import.large-upload-max-bytes=209715200"
    })
@Tag("perf")
@EnabledIfEnvironmentVariable(named = "PERF_LARGE_IMPORT", matches = "true")
class LargeImportHeapIntegrationTest extends ImportIntegrationTestBase {

  private static final String UPLOADS = "/api/import-uploads";
  private static final int SIZE_MB = setting("PERF_LARGE_IMPORT_MB", 50);
  private static final int BALLAST_MB = setting("PERF_LARGE_IMPORT_BALLAST_MB", 0);
  private static final boolean FULL = setting("PERF_LARGE_IMPORT_FULL", 0) == 1;
  private static final int MAX_LINES = 900_000;
  private static final int SENDERS = setting("PERF_LARGE_IMPORT_SENDERS", 8);
  private static final long MAX_BYTES = SIZE_MB * 1024L * 1024;
  private static final long MAX_ENTRY_BYTES = 64L * 1024 * 1024;
  private static final int MIB = 1024 * 1024;
  private static final Map<String, MemoryType> POOLS =
      ManagementFactory.getMemoryPoolMXBeans().stream()
          .collect(Collectors.toMap(pool -> pool.getName(), pool -> pool.getType()));

  @TempDir private Path directory;
  private final List<byte[]> ballast = new ArrayList<>();
  private final List<String> latencies = new ArrayList<>();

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

    @Override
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
          Thread.sleep(live ? 250 : 10);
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

  private Path csv(String fileName, long limit) throws IOException {
    return csv(fileName, limit, (int) (limit / MAX_LINES));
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

  private static long entry(ZipOutputStream zip, String name, Iterable<String> chunks)
      throws IOException {
    long size = 0;
    zip.putNextEntry(new ZipEntry(name));
    for (String chunk : chunks) {
      byte[] bytes = chunk.getBytes(StandardCharsets.UTF_8);
      size += bytes.length;
      zip.write(bytes);
    }
    zip.closeEntry();
    return size;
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
      long shared =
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
                                          + (index < 5
                                              ? header[index]
                                              : hangul(random, 40, letters))
                                          + "</t></si>")
                      .iterator());
      long sheet =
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
      if (rows == 300_000) {
        assertThat(shared).isBetween(MAX_ENTRY_BYTES * 9 / 10, MAX_ENTRY_BYTES);
        assertThat(sheet).isBetween(MAX_ENTRY_BYTES * 9 / 10, MAX_ENTRY_BYTES);
      }
      PerfReport.line(
          "- XLSX 줄 %,d, 공유 문자열 %,d개, 압축을 푼 시트 %,d바이트, 공유 문자열 %,d바이트."
              .formatted(rows, strings, sheet, shared));
    }
    return file;
  }

  private static void cell(StringBuilder text, int column, int row, int string) {
    text.append("<c r=\"").append((char) ('A' + column)).append(row);
    text.append("\" s=\"1\" t=\"s\"><v>").append(string).append("</v></c>");
  }

  private static void number(StringBuilder text, int column, int row, long value) {
    text.append("<c r=\"").append((char) ('A' + column)).append(row);
    text.append("\" s=\"2\"><v>").append(value).append("</v></c>");
  }

  private static String words(List<String> words, long seed, int length) {
    Random random = new Random(seed);
    StringBuilder text = new StringBuilder(length + 8);
    while (text.length() < length) {
      text.append(words.get(random.nextInt(words.size()))).append(' ');
    }
    return text.append(seed).toString();
  }

  private static int place(int row, int rows, int order, boolean mixed) {
    long[] steps = {7_368_787L, 15_485_863L, 32_452_843L, 49_979_687L};
    return mixed ? (int) ((row - 2) * steps[order] % rows) : row - 2;
  }

  private Path book(String name, int rows) throws IOException {
    boolean mixed = name.endsWith("-mixed");
    String kind = name.replace("-mixed", "");
    boolean few = kind.equals("few");
    int columns = kind.equals("customer") || kind.equals("memo") ? 10 : 22;
    int unique = columns == 10 ? 3 : 4;
    int memo = kind.equals("memo") ? 200 : 40;
    int shared = few ? 10_000 : rows * unique;
    Random random = new Random(1);
    List<String> words =
        IntStream.range(0, 3_000).mapToObj(index -> hangul(random, 2 + index % 3, 2_350)).toList();
    Path pieces = workbook("shape-" + kind + ".xlsx", 1, 10, 2);
    Path file = directory.resolve(kind + ".xlsx");
    String head = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
    String spread = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    String[] names = CUSTOMER_HEADER.split(",");
    try (var input = new ZipInputStream(Files.newInputStream(pieces));
        var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
      for (ZipEntry entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
        if (entry.getName().endsWith("sheet1.xml") || entry.getName().endsWith("Strings.xml")) {
          continue;
        }
        zip.putNextEntry(new ZipEntry(entry.getName()));
        input.transferTo(zip);
        zip.closeEntry();
      }
      long sheet =
          entry(
              zip,
              "xl/worksheets/sheet1.xml",
              () ->
                  IntStream.rangeClosed(0, rows + 2)
                      .mapToObj(
                          row -> {
                            if (row == 0) {
                              return head + "<worksheet xmlns=\"" + spread + "\"><sheetData>";
                            }
                            if (row == rows + 2) {
                              return "</sheetData></worksheet>";
                            }
                            StringBuilder text = new StringBuilder(1_000);
                            text.append("<row r=\"").append(row).append("\" spans=\"1:");
                            text.append(columns).append("\" x14ac:dyDescent=\"0.3\">");
                            for (int column = 0; column < columns; column++) {
                              if (row == 1) {
                                cell(text, column, row, column);
                              } else if (column == 0) {
                                number(text, column, row, row);
                              } else if (column == 2) {
                                text.append("<c r=\"C").append(row).append("\" s=\"1\"/>");
                              } else if (column == 1 || column == 3 || column == 4) {
                                int order = column == 1 ? 0 : column - 2;
                                cell(text, column, row, 122 + (place(row, rows, order, mixed) * unique + order) % shared);
                              } else if (column == 5 && unique == 4) {
                                cell(text, column, row, 122 + (place(row, rows, 3, mixed) * unique + 3) % shared);
                              } else if (column % 2 == 0) {
                                number(text, column, row, 1_000L + row * (long) column % 99_991);
                              } else {
                                cell(text, column, row, 22 + (row * 31 + column) % 100);
                              }
                            }
                            return text.append("</row>").toString().replace(" x14ac:dyDescent", " ht");
                          })
                      .iterator());
      long strings =
          entry(
              zip,
              "xl/sharedStrings.xml",
              () ->
                  IntStream.rangeClosed(-1, 122 + shared)
                      .mapToObj(
                          index -> {
                            if (index == -1) {
                              return head + "<sst xmlns=\"" + spread + "\">";
                            }
                            if (index == 122 + shared) {
                              return "</sst>";
                            }
                            int order = (index - 122) % unique;
                            String value =
                                index < names.length
                                    ? names[index]
                                    : index < 22
                                        ? "항목" + index
                                        : index < 122
                                            ? "구분" + index
                                            : order == 1
                                                ? "c" + index + "@example.invalid"
                                                : words(words, index, order == 2 ? memo : 4);
                            return "<si><t>"
                                + value
                                + "</t><phoneticPr fontId=\"1\" type=\"noConversion\"/></si>";
                          })
                      .iterator());
      PerfReport.line("- 푼 시트 %,d바이트, 푼 공유 문자열 %,d바이트.".formatted(sheet, strings));
    }
    return file;
  }

  private Path workbookWithPictures(Path source, int pictures) throws Exception {
    Path file = directory.resolve("pictures.xlsx");
    long left = MAX_BYTES - 2 * MIB - Files.size(source);
    byte[] noise = new byte[MIB];
    Random random = new Random(7);
    try (var input = new ZipInputStream(Files.newInputStream(source));
        var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
      for (ZipEntry entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
        zip.putNextEntry(new ZipEntry(entry.getName()));
        input.transferTo(zip);
        zip.closeEntry();
      }
      for (int picture = 0; picture < pictures; picture++) {
        zip.putNextEntry(new ZipEntry("xl/media/image" + picture + ".png"));
        for (long written = 0; written < left / pictures; written += MIB) {
          random.nextBytes(noise);
          zip.write(noise);
        }
        zip.closeEntry();
      }
    }
    return file;
  }

  private static String sha256(Path file) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
      input.transferTo(OutputStream.nullOutputStream());
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private long send(Cookie cookie, Path file) throws Exception {
    JsonNode created =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        UPLOADS,
                        "{\"fileName\":\""
                            + file.getFileName()
                            + "\",\"size\":"
                            + Files.size(file)
                            + ",\"sha256\":\""
                            + sha256(file)
                            + "\",\"targetType\":\"CUSTOMER\"}",
                        cookie))
                .andExpect(status().isCreated())
                .andReturn());
    long id = created.get("uploadId").longValue();
    try (var source = new RandomAccessFile(file.toFile(), "r")) {
      for (int part = 0; part < created.get("partCount").asInt(); part++) {
        long left = source.length() - source.getFilePointer();
        byte[] body = new byte[(int) Math.min(ImportLargeUploadPolicy.PART_BYTES, left)];
        source.readFully(body);
        mockMvc
            .perform(
                put(UPLOADS + "/" + id + "/parts/" + part)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .content(body)
                    .cookie(cookie)
                    .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                    .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
            .andExpect(status().isNoContent());
      }
    }
    return id;
  }

  private Void split(Cookie cookie, long id) throws Exception {
    assertThat(splitOutcome(cookie, id)).isEqualTo("COMPLETED:");
    return null;
  }

  private String splitOutcome(Cookie cookie, long id) throws Exception {
    mockMvc
        .perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "", cookie))
        .andExpect(status().isOk());
    long deadline = System.nanoTime() + Duration.ofMinutes(15).toNanos();
    String state;
    do {
      Thread.sleep(200);
      state =
          jdbcTemplate.queryForObject(
              "SELECT status || ':' || coalesce(failure_code, '') FROM import_upload WHERE id = ?",
              String.class,
              id);
    } while (state.startsWith("SPLITTING") && System.nanoTime() < deadline);
    return state;
  }

  private void mapIfNew(Cookie cookie, long batchId) throws Exception {
    if ("UPLOADED".equals(batchStatus(batchId))) {
      confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    }
  }

  private void preview(Cookie cookie, long batchId) throws Exception {
    mapIfNew(cookie, batchId);
    mockMvc
        .perform(authedGet("/api/import-batches/" + batchId + "/preview", cookie))
        .andExpect(status().isOk());
  }

  private List<Long> files(long uploadId) {
    return jdbcTemplate.queryForList(
        "SELECT b.id FROM import_batch b JOIN import_upload u ON u.session_id = b.session_id"
            + " WHERE u.id = ? ORDER BY b.id",
        Long.class,
        uploadId);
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

  private static final String SPLITS = System.getenv("PERF_CASE_SPLIT");
  private static final int PREVIEWS = setting("PERF_CASE_PREVIEWS", 2);
  private static final int RUNS = setting("PERF_CASE_RUNS", 2);
  private static final int ROW_BYTES = setting("PERF_CASE_ROW_BYTES", 100);
  private static final int UPLOADERS = setting("PERF_CASE_UPLOADERS", 0);
  private final AtomicLong uploads = new AtomicLong();

  @Test
  @EnabledIfEnvironmentVariable(named = "PERF_CASE_SPLIT", matches = ".+")
  void 나누기와_미리보기와_실행이_겹쳐도_힙이_모자라지_않는다() throws Exception {
    for (int held = 0; held < BALLAST_MB * 64; held++) {
      ballast.add(new byte[MIB / 64 - 16]);
    }
    PerfReport.section("겹친 일의 힙");
    PerfReport.line(
        "- 최대 힙 %dMB, 잡아 둔 양 %dMB, 파일 %dMB, 나누기 %s, 미리보기 %d건, 실행 %d건, 한 줄 %d바이트."
            .formatted(
                Runtime.getRuntime().maxMemory() / MIB,
                BALLAST_MB,
                SIZE_MB,
                SPLITS,
                PREVIEWS,
                RUNS,
                ROW_BYTES));
    Path pieces = csv("pieces.csv", 120_000L * ROW_BYTES, ROW_BYTES);
    List<Path> splits = new ArrayList<>();
    if (SPLITS.contains("csv")) {
      splits.add(csv("large.csv", MAX_BYTES));
    }
    if (SPLITS.contains("xlsx")) {
      splits.add(
          SIZE_MB >= 50
              ? workbook("large.xlsx", 300_000, 480_000, 11_172)
              : workbook("large.xlsx", 120_000, 480_000, 2));
    }
    if (SPLITS.contains("pictures")) {
      splits.add(workbookWithPictures(workbook("small.xlsx", 50_000, 50_000, 11_172), 2));
    }
    String kind = System.getenv("PERF_CASE_BOOK");
    if (kind != null && !kind.isBlank()) {
      int rows = setting("PERF_CASE_BOOK_ROWS", 100_000);
      Path book = book(kind, rows);
      splits.add(book);
      PerfReport.line("- 엑셀 %s %,d줄 %,d바이트.".formatted(kind, rows, Files.size(book)));
      Cookie alone = cookieOf(newStaff(OfficeMembershipRole.OWNER));
      long bookId = send(alone, book);
      long started = System.nanoTime();
      latency("엑셀을 혼자 나눌 때", alone, () -> split(alone, bookId));
      int saved =
          jdbcTemplate.queryForObject(
              "SELECT created_rows FROM import_upload WHERE id = ?", Integer.class, bookId);
      PerfReport.line(
          "- 혼자 나누기 %,dms, 나눈 줄 %,d."
              .formatted(Duration.ofNanos(System.nanoTime() - started).toMillis(), saved));
      assertThat(saved).isEqualTo(rows);
    }
    List<Path> direct =
        List.of(
            csv("direct.csv", 3_900_000L, 395),
            workbook("direct.xlsx", 9_990, 39_000, 11_000));
    for (Path file : splits) {
      PerfReport.line("- %s %,d바이트.".formatted(file.getFileName(), Files.size(file)));
    }
    for (Path file : direct) {
      assertThat(Files.size(file)).isBetween(3_000_000L, 4L * MIB);
    }
    Cookie busy = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long uploadId = send(busy, pieces);
    split(busy, uploadId);
    List<Long> batches = files(uploadId);
    PerfReport.line(
        "- 1만 줄 파일 %d개, 평균 %,d바이트.".formatted(batches.size(), Files.size(pieces) / batches.size()));
    assertThat(batches.size()).isGreaterThan(10);
    for (long batchId : batches) {
      mapIfNew(busy, batchId);
    }
    PerfReport.line("");
    PerfReport.line(
        "| 작업 | 시간(ms) | 시작 전 MB | 최고 MB | 수거 뒤 최고 MB | 수거 횟수 | 수거 시간(ms) | 가장 긴 멈춤(ms) |");
    PerfReport.line("|---|---|---|---|---|---|---|---|");
    AtomicLong previews = new AtomicLong();
    AtomicLong finished = new AtomicLong();
    for (int round = 0; round < 3; round++) {
      List<Long> running = batches.subList(round * 2, round * 2 + RUNS);
      String name = "%d번째".formatted(round + 1);
      latency(
          name,
          busy,
          () -> measured(name, () -> overlap(busy, running, batches, splits, direct, previews, finished)));
    }
    PerfReport.line("");
    PerfReport.line(
        "- 그동안 끝난 미리보기 %d건, 나누기 %d건, 한 번에 올리기 %d건."
            .formatted(previews.get(), finished.get(), uploads.get()));
    for (long batchId : batches.subList(0, 3 * RUNS)) {
      Map<String, Object> saved =
          jdbcTemplate.queryForMap(
              "SELECT count(*) AS total, count(*) FILTER (WHERE result = 'SUCCEEDED') AS saved"
                  + " FROM import_row_result WHERE batch_id = ?",
              batchId);
      PerfReport.line(
          "- 실행 %s, 저장한 줄 %s, 모든 줄 %s."
              .formatted(batchStatus(batchId), saved.get("saved"), saved.get("total")));
      assertThat(saved.get("saved")).isEqualTo(saved.get("total")).isNotEqualTo(0L);
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_upload WHERE created_rows <> total_rows",
                Integer.class))
        .isZero();
    assertThat(ballast).hasSize(BALLAST_MB * 64);
  }

  private Void overlap(
      Cookie busy,
      List<Long> running,
      List<Long> batches,
      List<Path> splits,
      List<Path> direct,
      AtomicLong previews,
      AtomicLong finished)
      throws Exception {
    AtomicBoolean working = new AtomicBoolean(true);
    long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    List<Callable<Void>> jobs = new ArrayList<>();
    for (long batchId : running) {
      executeBatch(busy, batchId);
    }
    jobs.add(
        () -> {
          try {
            finish(running);
            while (System.nanoTime() < until) {
              Thread.sleep(200);
            }
            return null;
          } finally {
            working.set(false);
          }
        });
    for (int viewer = 0; viewer < PREVIEWS; viewer++) {
      int first = 6 + viewer;
      jobs.add(
          () -> {
            for (int turn = first; working.get(); turn += 2) {
              preview(busy, batches.get(6 + turn % (batches.size() - 6)));
              previews.incrementAndGet();
            }
            return null;
          });
    }
    for (Path file : splits) {
      jobs.add(
          () -> {
            do {
              Cookie office = cookieOf(newStaff(OfficeMembershipRole.OWNER));
              split(office, send(office, file));
              finished.incrementAndGet();
            } while (working.get());
            return null;
          });
    }
    for (int uploader = 0; uploader < UPLOADERS; uploader++) {
      Path file = direct.get(uploader % direct.size());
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
                "- 진행: 실행 %s %s, 끝난 나누기 %d건, 끝난 올리기 %d건, 끝난 미리보기 %d건."
                    .formatted(
                        running,
                        running.stream().map(this::batchStatus).toList(),
                        finished.get(),
                        uploads.get(),
                        previews.get()));
            Thread.sleep(3_000);
          }
          return null;
        });
    for (String path : List.of("/actuator/health", "/api/customers")) {
      jobs.add(
          () -> {
            while (working.get()) {
              long asked = ManagementFactory.getRuntimeMXBean().getUptime();
              int answer =
                  mockMvc.perform(authedGet(path, busy)).andReturn().getResponse().getStatus();
              long answered = ManagementFactory.getRuntimeMXBean().getUptime();
              Files.writeString(
                  Path.of("/tmp/answers.txt"),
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

  @Test
  @DisabledIfEnvironmentVariable(named = "PERF_CASE_SPLIT", matches = ".+")
  void 운영_회원_서버와_같은_힙에서_한도_크기의_CSV와_XLSX를_나눈다() throws Exception {
    long heap = Runtime.getRuntime().maxMemory();
    assertThat(heap).isLessThanOrEqualTo(1024L * MIB);
    for (int held = 0; held < BALLAST_MB * 64; held++) {
      ballast.add(new byte[MIB / 64 - 16]);
    }
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    PerfReport.section("큰 파일 가져오기 힙");
    PerfReport.line(
        "- 최대 힙 %dMB, 프로세서 %d개, 파일 %dMB, 다른 일이 계속 쓰는 것으로 잡아 둔 양 %dMB."
            .formatted(
                heap / MIB, Runtime.getRuntime().availableProcessors(), SIZE_MB, BALLAST_MB));
    Path csv = csv("large.csv", MAX_BYTES);
    Path piecesCsv = csv("pieces.csv", 50L * MIB);
    Path xlsx =
        SIZE_MB >= 50
            ? workbook("large.xlsx", 300_000, 480_000, 11_172)
            : workbook("large.xlsx", SIZE_MB >= 20 ? 280_000 : 120_000, 480_000, 2);
    assertThat(Files.size(csv)).isBetween(MAX_BYTES - 1024, MAX_BYTES);
    assertThat(Files.size(xlsx)).isLessThanOrEqualTo(MAX_BYTES);
    PerfReport.line("- CSV %,d바이트, XLSX %,d바이트.".formatted(Files.size(csv), Files.size(xlsx)));
    PerfReport.line("");
    PerfReport.line(
        "| 작업 | 시간(ms) | 시작 전 MB | 최고 MB | 수거 뒤 최고 MB | 수거 횟수 | 수거 시간(ms) | 가장 긴 멈춤(ms) |");
    PerfReport.line("|---|---|---|---|---|---|---|---|");

    long csvUpload = measured("CSV 올리기", () -> send(cookie, csv));
    measured("CSV 나누기", () -> split(cookie, csvUpload));
    long xlsxUpload = measured("XLSX 올리기", () -> send(cookie, xlsx));
    measured("XLSX 나누기", () -> split(cookie, xlsxUpload));
    long piecesUpload = send(cookie, piecesCsv);
    split(cookie, piecesUpload);
    List<Long> pieces = files(piecesUpload);
    List<Long> workbookPieces = files(xlsxUpload);
    assertThat(pieces).hasSizeGreaterThan(20);
    assertThat(workbookPieces).isNotEmpty();
    measured(
        "1만 줄 미리보기 1건",
        () -> {
          preview(cookie, pieces.getFirst());
          return null;
        });
    latency("아무 일도 없을 때", cookie, () -> Thread.sleep(5_000));
    AtomicLong previews = new AtomicLong();
    together("XLSX 나누기와 미리보기 2건을 함께", false, xlsx, cookie, pieces, workbookPieces, previews);
    Cookie third = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long liveCsv = send(third, piecesCsv);
    measured("CSV 나누기, 실제로 쓰는 양", true, () -> split(third, liveCsv));
    long liveXlsx = send(third, xlsx);
    measured("XLSX 나누기, 실제로 쓰는 양", true, () -> split(third, liveXlsx));
    together(
        "XLSX 나누기와 미리보기 2건을 함께, 실제로 쓰는 양",
        true,
        xlsx,
        third,
        files(liveCsv),
        files(liveXlsx),
        previews);
    measured(
        "사무소 %d곳이 CSV를 동시에 올리기".formatted(SENDERS),
        () ->
            all(
                IntStream.range(0, SENDERS)
                    .<Callable<Void>>mapToObj(
                        sender -> {
                          Cookie cookieOfSender = cookieOf(newStaff(OfficeMembershipRole.OWNER));
                          return () -> {
                            send(cookieOfSender, csv);
                            return null;
                          };
                        })
                    .toList()));
    if (SIZE_MB > 50) {
      Cookie album = cookieOf(newStaff(OfficeMembershipRole.OWNER));
      Path pictures = workbookWithPictures(workbook("small.xlsx", 50_000, 50_000, 11_172), 2);
      long uploadId = send(album, pictures);
      String outcome = measured("사진이 든 XLSX 나누기", () -> splitOutcome(album, uploadId));
      PerfReport.line("");
      PerfReport.line("- 사진이 든 XLSX %,d바이트의 결과 %s.".formatted(Files.size(pictures), outcome));
      PerfReport.line("");
      assertThat(outcome).isEqualTo(SIZE_MB > 128 ? "FAILED:XLSX_TOO_LARGE" : "COMPLETED:");
    }
    Cookie busy = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long busyCsv = send(busy, piecesCsv);
    split(busy, busyCsv);
    long busyXlsx = send(busy, xlsx);
    split(busy, busyXlsx);
    List<Long> executed = files(busyCsv);
    List<Long> running = executed.subList(20, 22);
    long alone = executed.get(23);
    confirmMapping(busy, alone, CUSTOMER_MAPPING);
    measured(
        "가져오기 실행 1건",
        () -> {
          executeBatch(busy, alone);
          finish(List.of(alone));
          return null;
        });
    for (long batchId : running) {
      confirmMapping(busy, batchId, CUSTOMER_MAPPING);
      executeBatch(busy, batchId);
    }
    together(
        "XLSX 나누기, 미리보기 2건, 가져오기 실행 2건을 함께",
        false,
        xlsx,
        busy,
        executed,
        files(busyXlsx),
        previews);
    PerfReport.line("");
    PerfReport.line(
        "- 나누기가 끝난 때 실행 상태 %s, %s."
            .formatted(batchStatus(running.get(0)), batchStatus(running.get(1))));
    finish(running);
    twoOfficesAtOnce(
        csv, xlsx, busy, executed.subList(24, 26), executed, files(busyXlsx), previews);
    if (FULL) {
      runWholeSession(busy, busyCsv);
    }
    assertThat(ballast).hasSize(BALLAST_MB * 64);
    PerfReport.line("");
    PerfReport.line(
        "- 함께 잰 동안 끝난 미리보기 %d건, 만든 파일 CSV %d개, XLSX %d개."
            .formatted(previews.get(), pieces.size(), workbookPieces.size()));
    assertThat(previews.get()).isGreaterThan(3);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_upload WHERE created_rows <> total_rows",
                Integer.class))
        .isZero();
  }

  private void twoOfficesAtOnce(
      Path csv,
      Path xlsx,
      Cookie busy,
      List<Long> running,
      List<Long> pieces,
      List<Long> workbookPieces,
      AtomicLong previews)
      throws Exception {
    Cookie first = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie second = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (long batchId : running) {
      confirmMapping(busy, batchId, CUSTOMER_MAPPING);
      executeBatch(busy, batchId);
    }
    AtomicInteger left = new AtomicInteger(2);
    AtomicBoolean working = new AtomicBoolean(true);
    String name = "두 사무소가 CSV와 XLSX를 동시에 올려 나누고, 미리보기 2건, 가져오기 실행 2건을 함께";
    latency(
        name,
        busy,
        () ->
            measured(
                name,
                () ->
                    all(
                        List.of(
                            () -> sendAndSplit(first, csv, left, working),
                            () -> sendAndSplit(second, xlsx, left, working),
                            () -> previewWhile(busy, pieces.subList(1, 19), working, previews),
                            () -> previewWhile(busy, workbookPieces, working, previews)))));
    finish(running);
  }

  private Void sendAndSplit(Cookie cookie, Path file, AtomicInteger left, AtomicBoolean working)
      throws Exception {
    try {
      return split(cookie, send(cookie, file));
    } finally {
      if (left.decrementAndGet() == 0) {
        working.set(false);
      }
    }
  }

  private void runWholeSession(Cookie cookie, long uploadId) throws Exception {
    long sessionId =
        jdbcTemplate.queryForObject(
            "SELECT session_id FROM import_upload WHERE id = ?", Long.class, uploadId);
    List<Long> rest =
        files(uploadId).stream().filter(id -> !"COMPLETED".equals(batchStatus(id))).toList();
    for (long batchId : rest) {
      mapIfNew(cookie, batchId);
    }
    String chosen = sessionFiles(rest.stream().mapToLong(Long::longValue).toArray());
    String name = "묶음의 남은 파일 %d개를 끝까지 실행".formatted(rest.size());
    latency(
        name,
        cookie,
        () ->
            measured(
                name,
                () -> {
                  mockMvc
                      .perform(
                          jsonPostAs(
                              "/api/import-sessions/" + sessionId + "/execute", chosen, cookie))
                      .andExpect(status().isOk());
                  long deadline = System.nanoTime() + Duration.ofMinutes(60).toNanos();
                  String state;
                  do {
                    Thread.sleep(1_000);
                    state =
                        jdbcTemplate.queryForObject(
                            "SELECT status FROM import_session WHERE id = ?",
                            String.class,
                            sessionId);
                  } while ("RUNNING".equals(state) && System.nanoTime() < deadline);
                  PerfReport.line("");
                  PerfReport.line("- 묶음 상태 %s.".formatted(state));
                  PerfReport.line("");
                  return null;
                }));
    assertThat(files(uploadId)).allMatch(id -> "COMPLETED".equals(batchStatus(id)));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_record_link l JOIN import_batch b ON b.id = l.batch_id"
                    + " WHERE b.session_id = ?",
                Long.class,
                sessionId))
        .isEqualTo(
            jdbcTemplate.queryForObject(
                "SELECT created_rows FROM import_upload WHERE id = ?", Long.class, uploadId));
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

  private void finish(List<Long> batches) throws Exception {
    long deadline = System.nanoTime() + Duration.ofMinutes(10).toNanos();
    for (long batchId : batches) {
      while ("EXECUTING".equals(batchStatus(batchId)) && System.nanoTime() < deadline) {
        Thread.sleep(500);
      }
      assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
    }
  }

  private void together(
      String name,
      boolean live,
      Path xlsx,
      Cookie cookie,
      List<Long> pieces,
      List<Long> workbookPieces,
      AtomicLong previews)
      throws Exception {
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long otherXlsx = send(other, xlsx);
    AtomicBoolean splitting = new AtomicBoolean(true);
    latency(
        name,
        cookie,
        () ->
            measured(
                name,
                live,
                () ->
                    all(
                        List.of(
                            () -> {
                              try {
                                return split(other, otherXlsx);
                              } finally {
                                splitting.set(false);
                              }
                            },
                            () -> previewWhile(cookie, pieces.subList(1, 20), splitting, previews),
                            () -> previewWhile(cookie, workbookPieces, splitting, previews)))));
  }

  private Void previewWhile(
      Cookie cookie, List<Long> batches, AtomicBoolean splitting, AtomicLong done)
      throws Exception {
    for (long batchId : batches) {
      if (!splitting.get()) {
        break;
      }
      preview(cookie, batchId);
      done.incrementAndGet();
    }
    return null;
  }
}
