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
import com.sairo.be.global.support.BusinessNumbers;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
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
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

@IntegrationTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestPropertySource(properties = "sairo.document-part-upload-enabled=true")
@Tag("perf")
@EnabledIfEnvironmentVariable(named = "PERF_PART_UPLOAD", matches = "true")
class DocumentPartUploadHeapIntegrationTest extends CustomerIntegrationTestBase {

  private static final int MIB = 1024 * 1024;
  private static final int PART = ImportLargeUploadPolicy.PART_BYTES;
  private static final int RECEIVING = 8;
  private static final int ROUNDS = 4;
  private static final List<String> EVIDENCE =
      List.of("BROKERAGE_LICENSE", "BUSINESS_CERTIFICATE", "REPRESENTATIVE_QUALIFICATION");

  private record Sender(String uploads, String submission, Cookie cookie, int files, int size) {}

  private int applicants;

  @TestConfiguration(proxyBeanMethods = false)
  static class DiskStorageConfiguration {

    @Bean
    @Primary
    ObjectStorage diskStorage() throws IOException {
      return new PartUploadGate.DiskStorage(Files.createTempDirectory("sairo-documents-"));
    }
  }

  @AfterEach
  void open() {
    PartUploadGate.open();
  }

  private static long liveHeap() {
    System.gc();
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  private static byte[] pdf(int size, int seed) {
    byte[] content = new byte[size];
    Arrays.fill(content, (byte) ' ');
    byte[] head = ("%PDF-1.4 " + seed + "a").getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(head, 0, content, 0, head.length);
    return content;
  }

  private Sender contract() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "계약 매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update("UPDATE property SET address = '서울시 마포구 합정동 1' WHERE id = ?", property);
    LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
    long contract =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/properties/" + property + "/contracts",
                            "{\"dealType\":\"SALE\",\"managingMembershipId\":"
                                + owner.membership().getId()
                                + ",\"signedDate\":\""
                                + today
                                + "\",\"salePrice\":500000000,"
                                + "\"balanceDueDatePendingReason\":\"잔금일 협의 중\","
                                + "\"sellerLandlordParties\":[{\"name\":\"박매도\"}],"
                                + "\"buyerTenantParties\":[{\"name\":\"정매수\"}]}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("contractId")
            .longValue();
    String base = "/api/contracts/" + contract;
    return new Sender(base + "/document-uploads", base + "/documents", cookie, 1, 20 * MIB);
  }

  private static String businessNumber(int number) {
    String digits = "13131%04d".formatted(number);
    return IntStream.range(0, 10)
        .mapToObj(check -> digits + check)
        .filter(BusinessNumbers::hasValidChecksum)
        .findFirst()
        .orElseThrow();
  }

  private Sender evidence() throws Exception {
    int number = applicants++;
    String email = "heap" + number + "@example.com";
    saveEmailUser(email, "010-7000-%04d".formatted(number));
    Cookie cookie = login(email, PASSWORD);
    long registration =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/office-registrations",
                            """
                            {"entityType":"INDIVIDUAL","registrationAuthority":"서울특별시 종로구",
                             "realEstateLicenseNumber":"P-%d","businessRegistrationNumber":"%s",
                             "requestedOfficeName":"합성공인중개사","requestedRepresentativeName":"홍대표",
                             "requestedRepresentativePhone":"02-123-4567","requestedAddress":"서울 종로구 1",
                             "applicantRegistrationRelation":"REPRESENTATIVE"}
                            """
                                .formatted(number, businessNumber(number)),
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("registrationId")
            .longValue();
    String base = "/api/office-registrations/" + registration;
    return new Sender(
        base + "/evidence-uploads", base + "/evidence", cookie, EVIDENCE.size(), 10 * MIB);
  }

  private long start(Sender sender, String sha256) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        sender.uploads(),
                        "{\"fileName\":\"a.pdf\",\"size\":"
                            + sender.size()
                            + ",\"sha256\":\""
                            + sha256
                            + "\"}",
                        sender.cookie()))
                .andExpect(status().isCreated())
                .andReturn())
        .get("uploadId")
        .longValue();
  }

  private ResultActions part(Sender sender, long uploadId, int index, byte[] body)
      throws Exception {
    return mockMvc.perform(
        withSession(
            put(sender.uploads() + "/" + uploadId + "/parts/" + index)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(body),
            sender.cookie()));
  }

  private List<Long> uploaded(Sender sender) throws Exception {
    List<Long> ids = new ArrayList<>();
    for (int file = 0; file < sender.files(); file++) {
      byte[] content = pdf(sender.size(), file);
      long id = start(sender, HmacSupport.sha256Hex(content));
      for (int index = 0; index * (long) PART < content.length; index++) {
        int from = index * PART;
        part(
                sender,
                id,
                index,
                Arrays.copyOfRange(content, from, Math.min(content.length, from + PART)))
            .andExpect(status().isNoContent());
      }
      ids.add(id);
    }
    return ids;
  }

  private ResultActions submit(Sender sender, List<Long> uploadIds) throws Exception {
    MockMultipartHttpServletRequestBuilder request = multipart(sender.submission());
    for (long id : uploadIds) {
      request.param("uploadId", String.valueOf(id));
    }
    if (sender.files() == 1) {
      String contract = sender.submission().split("/")[3];
      Long revision =
          jdbcTemplate.queryForObject(
              "SELECT max(id) FROM contract_revision WHERE contract_id = ?",
              Long.class,
              Long.parseLong(contract));
      String today = LocalDate.now(ZoneId.of("Asia/Seoul")).toString();
      request
          .param("contractRevisionId", String.valueOf(revision))
          .param("documentType", "SALES_CONTRACT")
          .param("writtenDate", today)
          .param("deliveredDate", today)
          .param("piiReviewed", "true");
    } else {
      EVIDENCE.forEach(type -> request.param("evidenceType", type));
    }
    return mockMvc.perform(
        request
            .cookie(sender.cookie())
            .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE));
  }

  private void measure(String name, int assembling, Callable<Sender> sender) throws Exception {
    List<Sender> senders = new ArrayList<>();
    List<List<Long>> complete = new ArrayList<>();
    List<Sender> receivers = new ArrayList<>();
    List<Long> partial = new ArrayList<>();
    for (int index = 0; index < assembling; index++) {
      senders.add(sender.call());
      complete.add(uploaded(senders.get(index)));
    }
    for (int index = 0; index < 3; index++) {
      receivers.add(sender.call());
      partial.add(start(receivers.get(index), "a".repeat(64)));
    }
    Sender late = sender.call();
    List<Long> lateUpload = uploaded(late);
    byte[] body = new byte[PART];
    long before = liveHeap();
    PartUploadGate gate = PartUploadGate.close(assembling + RECEIVING);
    long held;
    try (ExecutorService workers = Executors.newFixedThreadPool(assembling + RECEIVING)) {
      List<Future<?>> results = new ArrayList<>();
      try {
        for (int index = 0; index < assembling; index++) {
          int turn = index;
          results.add(
              workers.submit(
                  () ->
                      submit(senders.get(turn), complete.get(turn))
                          .andExpect(status().is2xxSuccessful())));
        }
        for (int index = 0; index < RECEIVING; index++) {
          int turn = index;
          results.add(
              workers.submit(
                  () ->
                      part(receivers.get(turn % 3), partial.get(turn % 3), turn / 3, body)
                          .andExpect(status().isNoContent())));
        }
        assertThat(gate.arrived().await(40, TimeUnit.SECONDS)).isTrue();
        held = liveHeap();
        assertError(submit(late, lateUpload), ErrorCode.RATE_LIMITED);
        assertError(part(late, lateUpload.getFirst(), 0, body), ErrorCode.RATE_LIMITED);
      } finally {
        open();
      }
      for (Future<?> result : results) {
        result.get(1, TimeUnit.MINUTES);
      }
    }
    submit(late, lateUpload).andExpect(status().is2xxSuccessful());
    long after = liveHeap();
    PerfReport.line("| 작업 | 시작 전에 쓰던 MB | 함께 처리할 때 쓰는 MB | 끝난 뒤 쓰는 MB |");
    PerfReport.line("|---|---|---|---|");
    PerfReport.line(
        "| %s 제출 %d건과 조각 받기 %d건을 함께 | %d | %d | %d |"
            .formatted(name, assembling, RECEIVING, before / MIB, held / MIB, after / MIB));
    assertThat((held - before) / MIB).isLessThan(60L + RECEIVING * 3L + 26);

    List<Callable<Long>> work = new ArrayList<>();
    for (int round = 0; round < ROUNDS; round++) {
      for (int index = 0; index < assembling; index++) {
        Sender next = sender.call();
        List<Long> ids = uploaded(next);
        work.add(() -> timedSubmit(next, ids));
      }
    }
    HeapSampler sampler = new HeapSampler();
    List<Long> millis = new ArrayList<>();
    try (ExecutorService workers = Executors.newFixedThreadPool(assembling)) {
      for (Future<Long> result : workers.invokeAll(work, 2, TimeUnit.MINUTES)) {
        millis.add(result.get());
      }
    }
    PerfReport.line("\n- %s 연속 제출: %s.".formatted(name, sampler.stop().describe()));
    List<Long> sorted = millis.stream().sorted().toList();
    PerfReport.line(
        "- %s 제출 %d번: 중간 %,dms, 최대 %,dms.\n"
            .formatted(name, sorted.size(), sorted.get(sorted.size() / 2), sorted.getLast()));
    assertThat(millis).hasSize(assembling * ROUNDS);
  }

  private long timedSubmit(Sender sender, List<Long> uploadIds) throws Exception {
    long started = System.nanoTime();
    submit(sender, uploadIds).andExpect(status().is2xxSuccessful());
    return Duration.ofNanos(System.nanoTime() - started).toMillis();
  }

  @Test
  void 서버의_힙에서_동시_처리_상한까지_계약_서류와_증빙을_합친다() throws Exception {
    String expected = System.getenv("PERF_PART_UPLOAD_HEAP_MB");
    long heap = Runtime.getRuntime().maxMemory() / MIB;
    assertThat(expected).isNotBlank();
    assertThat(heap).isLessThanOrEqualTo(Long.parseLong(expected));
    PerfReport.section("나눠 올린 계약 서류와 증빙을 합칠 때의 힙, 최대 %dMB".formatted(heap));
    measure("계약 서류 20MB", 3, this::contract);
    measure("증빙 10MB 세 개", 2, this::evidence);
  }
}
