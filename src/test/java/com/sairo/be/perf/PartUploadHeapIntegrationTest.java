package com.sairo.be.perf;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

@IntegrationTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = "sairo.support-attachment-part-upload-enabled=true")
@Tag("perf")
@EnabledIfEnvironmentVariable(named = "PERF_PART_UPLOAD", matches = "true")
class PartUploadHeapIntegrationTest extends OpsConsoleTestBase {

  private static final int MIB = 1024 * 1024;
  private static final int SIZE = 20 * MIB;
  private static final int PART = ImportLargeUploadPolicy.PART_BYTES;
  private static final int ASSEMBLING = 3;
  private static final int RECEIVING = 8;
  private static final int ROUNDS = 4;

  private static volatile Gate gate;

  private record Gate(CountDownLatch arrived, CountDownLatch opened) {

    private Gate(int expected) {
      this(new CountDownLatch(expected), new CountDownLatch(1));
    }

    private void pass() {
      arrived.countDown();
      try {
        assertThat(opened.await(50, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException exception) {
        throw new IllegalStateException(exception);
      }
    }
  }

  private record Sender(String base, long inquiryId, Cookie cookie) {

    private String uploads() {
      return base + inquiryId + "/attachment-uploads";
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class DiskStorageConfiguration {

    @Bean
    @Primary
    ObjectStorage diskStorage() throws IOException {
      return new DiskStorage(Files.createTempDirectory("sairo-parts-"));
    }
  }

  private record DiskStorage(Path root) implements ObjectStorage {

    private Path path(String key) {
      return root.resolve(key.replace('/', '_'));
    }

    @Override
    public void put(String key, byte[] content, String contentType) {
      Gate current = gate;
      if (current != null) {
        current.pass();
      }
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

  @AfterEach
  void open() {
    Gate current = gate;
    gate = null;
    if (current != null) {
      current.opened().countDown();
    }
  }

  private static long liveHeap() {
    System.gc();
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  private static <T extends AbstractMockHttpServletRequestBuilder<T>> T signed(
      T request, Cookie cookie) {
    return request
        .cookie(cookie, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
  }

  private static byte[] pdf() {
    byte[] content = new byte[SIZE];
    Arrays.fill(content, (byte) ' ');
    byte[] head = "%PDF-1.4".getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(head, 0, content, 0, head.length);
    return content;
  }

  private Sender member() {
    TestData.Staff writer = staff(OfficeMembershipRole.OWNER);
    long inquiry = insertInquiry(writer.office().getId(), writer.user().getId());
    return new Sender("/api/support-inquiries/", inquiry, memberSession(writer));
  }

  private Sender operator() {
    Sender writer = member();
    return new Sender(
        "/api/ops/support-inquiries/",
        writer.inquiryId(),
        sessionOf(operator("김지원", OperatorRole.SUPPORT)));
  }

  private long start(Sender sender, String sha256) throws Exception {
    return AuthFlowSupport.json(
            post(
                    sender.uploads(),
                    "{\"fileName\":\"a.pdf\",\"size\":" + SIZE + ",\"sha256\":\"" + sha256 + "\"}",
                    sender.cookie())
                .andExpect(status().isCreated())
                .andReturn())
        .get("uploadId")
        .longValue();
  }

  private ResultActions part(Sender sender, long uploadId, int index, byte[] body)
      throws Exception {
    return mockMvc.perform(
        signed(
            put(sender.uploads() + "/" + uploadId + "/parts/" + index)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(body),
            sender.cookie()));
  }

  private long uploaded(Sender sender) throws Exception {
    byte[] content = pdf();
    long id = start(sender, HmacSupport.sha256Hex(content));
    for (int index = 0; index * (long) PART < SIZE; index++) {
      int from = index * PART;
      part(sender, id, index, Arrays.copyOfRange(content, from, Math.min(SIZE, from + PART)))
          .andExpect(status().isNoContent());
    }
    return id;
  }

  private ResultActions submit(Sender sender, long uploadId) throws Exception {
    return mockMvc.perform(
        signed(
            multipart(sender.base() + sender.inquiryId() + "/attachments")
                .param("uploadId", String.valueOf(uploadId))
                .param("fileName", "a.pdf"),
            sender.cookie()));
  }

  private void measure(String name, Callable<Sender> sender) throws Exception {
    List<Sender> senders = new ArrayList<>();
    List<Long> complete = new ArrayList<>();
    List<Long> partial = new ArrayList<>();
    for (int index = 0; index < ASSEMBLING; index++) {
      senders.add(sender.call());
      complete.add(uploaded(senders.get(index)));
      partial.add(start(senders.get(index), "a".repeat(64)));
    }
    Sender late = sender.call();
    long lateUpload = uploaded(late);
    byte[] body = new byte[PART];
    long before = liveHeap();
    Gate holding = new Gate(ASSEMBLING + RECEIVING);
    gate = holding;
    long held;
    try (ExecutorService workers = Executors.newFixedThreadPool(ASSEMBLING + RECEIVING)) {
      List<Future<?>> results = new ArrayList<>();
      try {
        for (int index = 0; index < ASSEMBLING; index++) {
          int turn = index;
          results.add(
              workers.submit(
                  () ->
                      submit(senders.get(turn), complete.get(turn))
                          .andExpect(status().isCreated())));
        }
        for (int index = 0; index < RECEIVING; index++) {
          int turn = index;
          results.add(
              workers.submit(
                  () ->
                      part(
                              senders.get(turn % ASSEMBLING),
                              partial.get(turn % ASSEMBLING),
                              turn / ASSEMBLING,
                              body)
                          .andExpect(status().isNoContent())));
        }
        assertThat(holding.arrived().await(40, TimeUnit.SECONDS)).isTrue();
        held = liveHeap();
        assertError(submit(late, lateUpload), ErrorCode.RATE_LIMITED);
        assertError(part(late, lateUpload, 0, body), ErrorCode.RATE_LIMITED);
      } finally {
        open();
      }
      for (Future<?> result : results) {
        result.get(1, TimeUnit.MINUTES);
      }
    }
    submit(late, lateUpload).andExpect(status().isCreated());
    long after = liveHeap();
    PerfReport.line(
        "| %s, 20MB 합치기 %d건과 조각 받기 %d건을 함께 | %d | %d | %d |"
            .formatted(name, ASSEMBLING, RECEIVING, before / MIB, held / MIB, after / MIB));
    assertThat((held - before) / MIB).isLessThan(ASSEMBLING * 20L + RECEIVING * 3L + 26);

    List<Long> alone = new ArrayList<>();
    for (int round = 0; round < ROUNDS; round++) {
      alone.add(timedSubmit(late, uploaded(late)));
    }
    HeapSampler sampler = new HeapSampler();
    List<Long> together = new ArrayList<>();
    try (ExecutorService workers = Executors.newFixedThreadPool(ASSEMBLING + RECEIVING)) {
      for (int round = 0; round < ROUNDS; round++) {
        List<Callable<Long>> work = new ArrayList<>();
        List<Long> receiving = new ArrayList<>();
        for (Sender each : senders) {
          long upload = uploaded(each);
          receiving.add(start(each, String.valueOf(round).repeat(64)));
          work.add(() -> timedSubmit(each, upload));
        }
        for (int index = 0; index < RECEIVING; index++) {
          int turn = index;
          work.add(
              () -> {
                part(
                        senders.get(turn % ASSEMBLING),
                        receiving.get(turn % ASSEMBLING),
                        turn / ASSEMBLING,
                        body)
                    .andExpect(status().isNoContent());
                return null;
              });
        }
        for (Future<Long> result : workers.invokeAll(work, 2, TimeUnit.MINUTES)) {
          Long millis = result.get();
          if (millis != null) {
            together.add(millis);
          }
        }
      }
    }
    PerfReport.line("\n- %s 반복 처리: %s.\n".formatted(name, sampler.stop().describe()));
    PerfReport.line("| 20MB 마지막 제출 | 표본 | 중간(ms) | 최대(ms) |");
    PerfReport.line("|---|---|---|---|");
    report(name + ", 혼자", alone);
    report(name + ", 합치기 3건과 조각 받기 8건을 함께", together);
    PerfReport.line("");
    assertThat(together).hasSize(ASSEMBLING * ROUNDS);
  }

  private long timedSubmit(Sender sender, long uploadId) throws Exception {
    long started = System.nanoTime();
    submit(sender, uploadId).andExpect(status().isCreated());
    return Duration.ofNanos(System.nanoTime() - started).toMillis();
  }

  private static void report(String name, List<Long> samples) {
    List<Long> sorted = samples.stream().sorted().toList();
    PerfReport.line(
        "| %s | %d | %,d | %,d |"
            .formatted(name, sorted.size(), sorted.get(sorted.size() / 2), sorted.getLast()));
  }

  @Test
  void 서버의_힙에서_동시_처리_상한까지_나눠_올린_파일을_합친다() throws Exception {
    String expected = System.getenv("PERF_PART_UPLOAD_HEAP_MB");
    long heap = Runtime.getRuntime().maxMemory() / MIB;
    assertThat(expected).isNotBlank();
    assertThat(heap).isLessThanOrEqualTo(Long.parseLong(expected));
    PerfReport.section("나눠 올린 파일을 합칠 때의 힙, 최대 %dMB".formatted(heap));
    PerfReport.line("| 작업 | 시작 전에 쓰던 MB | 함께 처리할 때 쓰는 MB | 끝난 뒤 쓰는 MB |");
    PerfReport.line("|---|---|---|---|");
    measure("회원 문의 첨부", this::member);
    PerfReport.line("| 작업 | 시작 전에 쓰던 MB | 함께 처리할 때 쓰는 MB | 끝난 뒤 쓰는 MB |");
    PerfReport.line("|---|---|---|---|");
    measure("운영자 문의 첨부", this::operator);
  }
}
