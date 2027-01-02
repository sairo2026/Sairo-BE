package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.migration.service.ImportUploadScheduler;
import com.sairo.be.domain.migration.service.ImportUploadSplitter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.support.service.AttachmentScanDispatcher;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.support-attachment-part-upload-enabled=true")
class SupportAttachmentPartUploadIntegrationTest extends OpsConsoleTestBase {

  private static final int PART = ImportLargeUploadPolicy.PART_BYTES;
  private static final String MEMBER = "/api/support-inquiries/";
  private static final String OPS = "/api/ops/support-inquiries/";

  @MockitoSpyBean private InMemoryObjectStorage storage;
  @MockitoSpyBean private AttachmentScanDispatcher scans;
  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;

  private TestData.Staff writer;
  private Cookie writerCookie;
  private Operator support;
  private Cookie supportCookie;
  private long inquiryId;

  @BeforeEach
  void prepareInquiry() {
    jdbcTemplate.update("DELETE FROM deletion_pending_object");
    writer = staff(OfficeMembershipRole.OWNER);
    writerCookie = memberSession(writer);
    support = operator("김지원", OperatorRole.SUPPORT);
    supportCookie = sessionOf(support);
    inquiryId = insertInquiry(writer.office().getId(), writer.user().getId());
  }

  private static byte[] pdf(int size) {
    byte[] content = new byte[size];
    Arrays.fill(content, (byte) ' ');
    byte[] head = "%PDF-1.4".getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(head, 0, content, 0, head.length);
    return content;
  }

  private static <T extends AbstractMockHttpServletRequestBuilder<T>> T signed(
      T request, Cookie cookie) {
    return request
        .cookie(cookie, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
  }

  private static String url(String base, long inquiry) {
    return base + inquiry + "/attachment-uploads";
  }

  private ResultActions start(String base, long inquiry, Cookie cookie, byte[] content)
      throws Exception {
    return post(
        url(base, inquiry),
        "{\"fileName\":\"file.pdf\",\"size\":"
            + content.length
            + ",\"sha256\":\""
            + HmacSupport.sha256Hex(content)
            + "\"}",
        cookie);
  }

  private ResultActions part(
      String base, long inquiry, Cookie cookie, long uploadId, int index, byte[] content)
      throws Exception {
    int from = index * PART;
    return mockMvc.perform(
        signed(
            put(url(base, inquiry) + "/" + uploadId + "/parts/" + index)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(Arrays.copyOfRange(content, from, Math.min(content.length, from + PART))),
            cookie));
  }

  private long started(String base, Cookie cookie, byte[] content) throws Exception {
    return AuthFlowSupport.json(
            start(base, inquiryId, cookie, content).andExpect(status().isCreated()).andReturn())
        .get("uploadId")
        .longValue();
  }

  private long uploaded(String base, Cookie cookie, byte[] content) throws Exception {
    long id = started(base, cookie, content);
    for (int index = 0; index * (long) PART < content.length; index++) {
      part(base, inquiryId, cookie, id, index, content).andExpect(status().isNoContent());
    }
    return id;
  }

  private ResultActions submit(
      String base, long inquiry, Cookie cookie, long uploadId, String fileName, byte[] file)
      throws Exception {
    var request = multipart(base + inquiry + "/attachments");
    if (file != null) {
      request.file(new MockMultipartFile("file", "a.pdf", "application/pdf", file));
    }
    if (fileName != null) {
      request.param("fileName", fileName);
    }
    return mockMvc.perform(signed(request.param("uploadId", String.valueOf(uploadId)), cookie));
  }

  private String attachmentKey() {
    return jdbcTemplate.queryForObject(
        "SELECT object_key FROM support_inquiry_attachment ORDER BY id DESC LIMIT 1", String.class);
  }

  private void close() {
    jdbcTemplate.update(
        "UPDATE support_inquiry SET status = 'CLOSED', closed_at = now() WHERE id = ?", inquiryId);
  }

  @Test
  void 회원과_운영자가_나눠_보낸_첨부를_원래_이름으로_등록하고_조각을_지운다() throws Exception {
    byte[] content = pdf(PART + 10);
    for (String base : List.of(MEMBER, OPS)) {
      Cookie cookie = base.equals(MEMBER) ? writerCookie : supportCookie;
      long id = started(base, cookie, content);
      part(base, inquiryId, cookie, id, 1, content).andExpect(status().isNoContent());
      assertError(
          submit(base, inquiryId, cookie, id, "안내문.pdf", null), ErrorCode.INVALID_TRANSITION);
      assertThat(started(base, cookie, content)).isEqualTo(id);
      part(base, inquiryId, cookie, id, 0, content).andExpect(status().isNoContent());

      submit(base, inquiryId, cookie, id, "안내문.pdf", null)
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.fileName").value("안내문.pdf"))
          .andExpect(jsonPath("$.mediaType").value("application/pdf"))
          .andExpect(jsonPath("$.sizeBytes").value(content.length))
          .andExpect(jsonPath("$.scanStatus").value("PENDING"));

      assertThat(storage.find(attachmentKey()))
          .hasValueSatisfying(saved -> assertThat(saved).isEqualTo(content));
      assertThat(count("SELECT count(*) FROM import_upload_part")).isZero();
      mockMvc
          .perform(get(url(base, inquiryId) + "/" + id).cookie(cookie))
          .andExpect(jsonPath("$.status").value("COMPLETED"));
      assertError(
          submit(base, inquiryId, cookie, id, "안내문.pdf", null), ErrorCode.INVALID_TRANSITION);
    }
    assertThat(
            count(
                "SELECT count(*) FROM support_inquiry_attachment WHERE inquiry_id = ?"
                    + " AND uploaded_by_user_id = ? AND uploaded_by_operator_id IS NULL",
                inquiryId,
                writer.user().getId()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM support_inquiry_attachment WHERE inquiry_id = ?"
                    + " AND uploaded_by_operator_id = ? AND uploaded_by_user_id IS NULL",
                inquiryId,
                support.id()))
        .isEqualTo(1);
    assertThat(auditCount("SUPPORT_ATTACHMENT_UPLOADED")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM deletion_pending_object")).isZero();
  }

  @Test
  void 문의_상세가_나눠_올릴_수_있는지와_한도를_알려_준다() throws Exception {
    for (String base : List.of(MEMBER, OPS)) {
      Cookie cookie = base.equals(MEMBER) ? writerCookie : supportCookie;
      mockMvc
          .perform(get(base + inquiryId).cookie(cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.attachmentUpload.enabled").value(true))
          .andExpect(jsonPath("$.attachmentUpload.maxBytes").value(20971520))
          .andExpect(
              jsonPath(
                  "$.attachmentUpload.extensions", Matchers.contains("jpeg", "jpg", "pdf", "png")));
    }
  }

  private void assertHidden(String base, long inquiry, Cookie cookie, long uploadId, byte[] content)
      throws Exception {
    String upload = url(base, inquiry) + "/" + uploadId;
    assertError(mockMvc.perform(get(upload).cookie(cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(part(base, inquiry, cookie, uploadId, 0, content), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        submit(base, inquiry, cookie, uploadId, "a.pdf", null), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(signed(delete(upload), cookie)), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 같은_사무소_대표나_다른_회원은_남의_문의에_나눠_올리거나_남의_올리기를_볼_수_없다() throws Exception {
    byte[] content = pdf(20);
    TestData data = new TestData(appUserRepository, officeRepository, officeMembershipRepository);
    TestData.Staff agent =
        data.approvedStaffIn(
            writer.office(),
            appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()),
            OfficeMembershipRole.AGENT);
    Cookie agentCookie = memberSession(agent);
    inquiryId = insertInquiry(writer.office().getId(), agent.user().getId());
    long id = uploaded(MEMBER, agentCookie, content);
    Cookie stranger = memberSession(staff(OfficeMembershipRole.OWNER));
    for (Cookie cookie : List.of(writerCookie, stranger)) {
      assertError(start(MEMBER, inquiryId, cookie, content), ErrorCode.RESOURCE_NOT_FOUND);
      assertHidden(MEMBER, inquiryId, cookie, id, content);
    }
    long another = insertInquiry(writer.office().getId(), agent.user().getId());
    assertHidden(MEMBER, another, agentCookie, id, content);
    assertThat(count("SELECT count(*) FROM support_inquiry_attachment")).isZero();
    assertThat(count("SELECT count(*) FROM import_upload_part")).isEqualTo(1);
  }

  @Test
  void 운영자_올리기는_시작한_고객지원_운영자만_잇고_번호가_같은_회원의_올리기와_섞이지_않는다() throws Exception {
    byte[] content = pdf(20);
    long id = uploaded(OPS, supportCookie, content);
    assertHidden(OPS, inquiryId, sessionOf(operator("박상담", OperatorRole.SUPPORT)), id, content);
    assertHidden(MEMBER, inquiryId, writerCookie, id, content);
    Cookie privacy = sessionOf(operator("최개인", OperatorRole.PRIVACY));
    assertError(start(OPS, inquiryId, privacy, content), ErrorCode.FORBIDDEN);
    assertError(part(OPS, inquiryId, privacy, id, 0, content), ErrorCode.FORBIDDEN);
    assertError(start(OPS, inquiryId, writerCookie, content), ErrorCode.UNAUTHENTICATED);
    assertError(start(MEMBER, inquiryId, supportCookie, content), ErrorCode.UNAUTHENTICATED);

    for (int upload = 0; upload < 10; upload++) {
      jdbcTemplate.update(
          "INSERT INTO import_upload (kind, subject_id, user_id, file_name, file_size,"
              + " file_sha256, part_bytes, part_count, created_at, updated_at)"
              + " VALUES ('SUPPORT_ATTACHMENT', ?, ?, 'file.pdf', 20, ?, 20, 1, now(), now())",
          inquiryId,
          support.id(),
          "a".repeat(64));
    }
    long member = count("SELECT max(id) FROM import_upload");
    assertHidden(OPS, inquiryId, supportCookie, member, content);
    start(OPS, inquiryId, supportCookie, pdf(21)).andExpect(status().isCreated());
  }

  @Test
  void 이름이_없거나_파일을_함께_보내거나_형식과_크기가_맞지_않으면_막는다() throws Exception {
    for (String base : List.of(MEMBER, OPS)) {
      Cookie cookie = base.equals(MEMBER) ? writerCookie : supportCookie;
      long id = uploaded(base, cookie, pdf(20));
      assertError(submit(base, inquiryId, cookie, id, null, null), ErrorCode.INVALID_REQUEST)
          .andExpect(jsonPath("$.fieldErrors[0].field").value("fileName"))
          .andExpect(jsonPath("$.fieldErrors[0].code").value("REQUIRED"));
      assertError(submit(base, inquiryId, cookie, id, "a.pdf", pdf(20)), ErrorCode.INVALID_REQUEST)
          .andExpect(jsonPath("$.fieldErrors[0].field").value("uploadId"))
          .andExpect(jsonPath("$.fieldErrors[0].code").value("NOT_ALLOWED"));
      for (String name : List.of("a.png", "a.exe")) {
        assertError(
            submit(base, inquiryId, cookie, id, name, null),
            base.equals(MEMBER)
                ? ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED
                : ErrorCode.INVALID_REQUEST);
      }
      assertError(
          post(
              url(base, inquiryId),
              "{\"fileName\":\"a.pdf\",\"size\":20971521,\"sha256\":\"" + "a".repeat(64) + "\"}",
              cookie),
          ErrorCode.INVALID_REQUEST);
    }
    assertThat(count("SELECT count(*) FROM support_inquiry_attachment")).isZero();
    assertThat(count("SELECT count(*) FROM import_upload_part")).isEqualTo(2);
  }

  @Test
  void 문의당_개수를_넘으면_저장하지_않고_받은_조각을_남긴다() throws Exception {
    for (String base : List.of(MEMBER, OPS)) {
      boolean member = base.equals(MEMBER);
      Cookie cookie = member ? writerCookie : supportCookie;
      for (int saved = 0; saved < (member ? 10 : 5); saved++) {
        jdbcTemplate.update(
            "INSERT INTO support_inquiry_attachment (inquiry_id, object_key, file_name,"
                + " media_type, size_bytes, uploaded_by_user_id, uploaded_by_operator_id,"
                + " scan_status) VALUES (?, ?, 'a.pdf', 'application/pdf', 1, ?, ?, 'PENDING')",
            inquiryId,
            "support-inquiries/" + inquiryId + "/" + UUID.randomUUID() + ".pdf",
            member ? writer.user().getId() : null,
            member ? null : support.id());
      }
      long id = uploaded(base, cookie, pdf(20));
      assertError(
          submit(base, inquiryId, cookie, id, "a.pdf", null),
          member ? ErrorCode.ATTACHMENT_LIMIT_EXCEEDED : ErrorCode.INVALID_REQUEST);
    }
    assertThat(count("SELECT count(*) FROM import_upload_part")).isEqualTo(2);
    assertThat(count("SELECT count(*) FROM deletion_pending_object")).isZero();
  }

  @Test
  void 닫힌_문의에_회원이_등록하면_다시_열리고_운영자는_시작도_등록도_할_수_없다() throws Exception {
    long operatorUpload = uploaded(OPS, supportCookie, pdf(20));
    long memberUpload = uploaded(MEMBER, writerCookie, pdf(21));
    close();
    assertError(start(OPS, inquiryId, supportCookie, pdf(22)), ErrorCode.INVALID_TRANSITION);
    assertError(
        part(OPS, inquiryId, supportCookie, operatorUpload, 0, pdf(20)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        submit(OPS, inquiryId, supportCookie, operatorUpload, "a.pdf", null),
        ErrorCode.INVALID_TRANSITION);

    submit(MEMBER, inquiryId, writerCookie, memberUpload, "a.pdf", null)
        .andExpect(status().isCreated());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM support_inquiry WHERE id = ?", String.class, inquiryId))
        .isEqualTo("OPEN");
  }

  @Test
  void 등록에_실패하면_최종_파일만_지우고_받은_조각으로_다시_제출할_수_있다() throws Exception {
    for (String base : List.of(MEMBER, OPS)) {
      Cookie cookie = base.equals(MEMBER) ? writerCookie : supportCookie;
      long id = uploaded(base, cookie, pdf(20));
      clearInvocations(storage);
      doThrow(new IllegalStateException("합성 실패")).when(scans).dispatch(anyLong());
      assertError(submit(base, inquiryId, cookie, id, "a.pdf", null), ErrorCode.INTERNAL_ERROR);

      ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
      verify(storage).put(key.capture(), any(), eq("application/pdf"), eq(ObjectStorage.PUT_LIMIT));
      assertThat(key.getValue()).startsWith("support-inquiries/" + inquiryId + "/");
      assertThat(storage.find(key.getValue())).isEmpty();
      assertThat(count("SELECT count(*) FROM support_inquiry_attachment")).isZero();
      assertThat(count("SELECT count(*) FROM import_upload_part")).isEqualTo(1);
      assertThat(count("SELECT count(*) FROM deletion_pending_object")).isZero();

      doNothing().when(scans).dispatch(anyLong());
      submit(base, inquiryId, cookie, id, "a.pdf", null).andExpect(status().isCreated());
      jdbcTemplate.update("DELETE FROM support_inquiry_attachment");
    }
  }

  @Test
  void 응답을_못_받고_다시_제출해도_첨부는_하나만_생긴다() throws Exception {
    for (String base : List.of(MEMBER, OPS)) {
      Cookie cookie = base.equals(MEMBER) ? writerCookie : supportCookie;
      long id = uploaded(base, cookie, pdf(20));
      CountDownLatch storing = new CountDownLatch(1);
      CountDownLatch released = new CountDownLatch(1);
      doAnswer(
              call -> {
                storing.countDown();
                assertThat(released.await(30, TimeUnit.SECONDS)).isTrue();
                return call.callRealMethod();
              })
          .when(storage)
          .put(anyString(), any(), eq("application/pdf"), eq(ObjectStorage.PUT_LIMIT));
      try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
        Future<ResultActions> first =
            worker.submit(() -> submit(base, inquiryId, cookie, id, "a.pdf", null));
        try {
          assertThat(storing.await(30, TimeUnit.SECONDS)).isTrue();
          assertError(submit(base, inquiryId, cookie, id, "a.pdf", null), ErrorCode.RATE_LIMITED)
              .andExpect(jsonPath("$.retryAfterSeconds").value(2));
        } finally {
          released.countDown();
        }
        first.get(30, TimeUnit.SECONDS).andExpect(status().isCreated());
      }
      assertError(submit(base, inquiryId, cookie, id, "a.pdf", null), ErrorCode.INVALID_TRANSITION);
      mockMvc
          .perform(get(url(base, inquiryId) + "/" + id).cookie(cookie))
          .andExpect(jsonPath("$.status").value("COMPLETED"));
      assertThat(count("SELECT count(*) FROM support_inquiry_attachment")).isEqualTo(1);
      jdbcTemplate.update("DELETE FROM support_inquiry_attachment");
    }
  }

  @Test
  void 저장하는_사이_다른_서버가_먼저_등록하면_나중_제출은_파일을_지우고_첨부를_만들지_않는다() throws Exception {
    for (String base : List.of(MEMBER, OPS)) {
      Cookie cookie = base.equals(MEMBER) ? writerCookie : supportCookie;
      long id = uploaded(base, cookie, pdf(20));
      List<String> keys = new ArrayList<>();
      doAnswer(
              call -> {
                keys.add(call.getArgument(0));
                jdbcTemplate.update(
                    "UPDATE import_upload SET status = 'COMPLETED' WHERE id = ?", id);
                return call.callRealMethod();
              })
          .when(storage)
          .put(anyString(), any(), eq("application/pdf"), eq(ObjectStorage.PUT_LIMIT));

      assertError(submit(base, inquiryId, cookie, id, "a.pdf", null), ErrorCode.INVALID_TRANSITION);

      assertThat(keys).hasSize(1);
      assertThat(storage.find(keys.getFirst())).isEmpty();
      assertThat(count("SELECT count(*) FROM support_inquiry_attachment")).isZero();
      assertThat(count("SELECT count(*) FROM deletion_pending_object")).isZero();
    }
  }

  @Test
  void 취소하거나_하루가_지난_첨부_조각은_지운다() throws Exception {
    long cancelled = uploaded(MEMBER, writerCookie, pdf(20));
    mockMvc
        .perform(signed(delete(url(MEMBER, inquiryId) + "/" + cancelled), writerCookie))
        .andExpect(status().isNoContent());
    assertThat(count("SELECT count(*) FROM import_upload_part")).isZero();

    uploaded(MEMBER, writerCookie, pdf(21));
    uploaded(OPS, supportCookie, pdf(22));
    List<String> keys =
        jdbcTemplate.queryForList("SELECT object_key FROM import_upload_part", String.class);
    assertThat(keys).hasSize(2).allSatisfy(key -> assertThat(storage.find(key)).isPresent());
    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '25 hours'");

    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();

    assertThat(keys).allSatisfy(key -> assertThat(storage.find(key)).isEmpty());
    assertThat(count("SELECT count(*) FROM import_upload_part")).isZero();
    assertThat(count("SELECT count(*) FROM deletion_pending_object")).isZero();
  }
}
