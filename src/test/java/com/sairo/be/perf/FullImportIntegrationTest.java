package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.migration.service.StaffWorkPoller;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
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
@EnabledIfEnvironmentVariable(named = "PERF_FULL_IMPORT", matches = "true")
class FullImportIntegrationTest extends ImportIntegrationTestBase {

  private static final String UPLOADS = "/api/import-uploads";
  private static final String SESSIONS = "/api/import-sessions/";
  private static final String TYPE = System.getenv("PERF_FULL_IMPORT_TYPE");
  private static final int ROWS = setting("PERF_FULL_IMPORT_ROWS", 30_000);
  private static final int MINUTES = setting("PERF_FULL_IMPORT_MINUTES", 280);

  @TempDir private Path directory;
  @Autowired private StaffWorkPoller poller;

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

  private Path csv() throws IOException {
    Path file = directory.resolve("full.csv");
    boolean customer = TYPE.equals("CUSTOMER");
    try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(file))) {
      output.write(
          ((customer ? CUSTOMER_HEADER : PROPERTY_HEADER) + "\n").getBytes(StandardCharsets.UTF_8));
      for (int row = 1; row <= ROWS; row++) {
        String line =
            customer
                ? "C-%d,합성고객%d,010-%04d-%04d,c%d@example.invalid,합성 메모 %d 방 두 개와 주차를 원함\n"
                    .formatted(row, row, row / 10_000, row % 10_000, row, row)
                : "P-%d,합성매물%d,합성시 시험구 견본로 %d,%d동 %d호,24.5,10,2027-03-01,공실\n"
                    .formatted(row, row, row / 200 + 1, row / 50 % 4 + 101, row % 50 + 101);
        output.write(line.getBytes(StandardCharsets.UTF_8));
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
                            + "\",\"targetType\":\"" + TYPE + "\"}",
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

  private static long millis(long started) {
    return Duration.ofNanos(System.nanoTime() - started).toMillis();
  }

  @Test
  void 큰_파일_하나를_올려_끝까지_저장한다() throws Exception {
    long began = System.nanoTime();
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Path file = csv();
    PerfReport.section("%s %,d줄을 끝까지 저장".formatted(TYPE, ROWS));
    long started = System.nanoTime();
    long upload = send(cookie, file);
    PerfReport.line("- 파일 %,d바이트, 올리기 %,dms.".formatted(Files.size(file), millis(started)));
    started = System.nanoTime();
    assertThat(splitOutcome(cookie, upload)).isEqualTo("COMPLETED:");
    long session =
        jdbcTemplate.queryForObject(
            "SELECT session_id FROM import_upload WHERE id = ?", Long.class, upload);
    long[] batches =
        jdbcTemplate
            .queryForList(
                "SELECT id FROM import_batch WHERE session_id = ? ORDER BY id", Long.class, session)
            .stream()
            .mapToLong(Long::longValue)
            .toArray();
    PerfReport.line("- 나누기 %,dms, 파일 %d개.".formatted(millis(started), batches.length));
    confirmMapping(
        cookie, batches[0], TYPE.equals("CUSTOMER") ? CUSTOMER_MAPPING : PROPERTY_MAPPING);
    started = System.nanoTime();
    JsonNode applied =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        SESSIONS + session + "/mapping",
                        "{\"batchId\":" + batches[0] + "}",
                        cookie))
                .andExpect(status().isOk())
                .andReturn());
    PerfReport.line(
        "- 나머지 파일에 열 연결 적용 %,dms, 적용 %d개, 건너뜀 %d개."
            .formatted(
                millis(started), applied.get("applied").size(), applied.get("skipped").size()));
    assertThat(applied.get("applied")).hasSize(batches.length - 1);
    started = System.nanoTime();
    mockMvc
        .perform(jsonPostAs(SESSIONS + session + "/execute", sessionFiles(batches), cookie))
        .andExpect(status().isOk());
    PerfReport.line("- 실행 접수 %,dms.".formatted(millis(started)));
    PerfReport.line("| 파일 | 시간(ms) | 저장한 줄 | 실패 | 지금까지(초) |");
    PerfReport.line("| --- | --- | --- | --- | --- |");
    long last = started;
    int done = 0;
    while (done < batches.length
        && System.nanoTime() - began < TimeUnit.MINUTES.toNanos(MINUTES)) {
      Thread.sleep(200);
      poller.poll();
      Map<String, Object> batch =
          jdbcTemplate.queryForMap(
              "SELECT status, coalesce(succeeded_count, 0) AS saved,"
                  + " coalesce(failed_count, 0) AS failed FROM import_batch WHERE id = ?",
              batches[done]);
      if (List.of("COMPLETED", "FAILED").contains(batch.get("status"))) {
        done++;
        PerfReport.line(
            "| %d | %d | %s | %s | %d |"
                .formatted(
                    done, millis(last), batch.get("saved"), batch.get("failed"), millis(started) / 1_000));
        last = System.nanoTime();
      }
    }
    long saved =
        jdbcTemplate.queryForObject(
            "SELECT coalesce(sum(succeeded_count), 0) FROM import_batch WHERE session_id = ?",
            Long.class,
            session);
    PerfReport.line(
        "- %s: 파일 %d/%d개, 저장한 줄 %,d, 실행 %,d초, 초당 %d줄."
            .formatted(
                done == batches.length ? "끝까지 저장" : "정한 시간에 멈춤",
                done,
                batches.length,
                saved,
                millis(started) / 1_000,
                saved * 1_000 / Math.max(1, millis(started))));
    assertThat(saved).isGreaterThanOrEqualTo(done * 9_000L);
  }
}
