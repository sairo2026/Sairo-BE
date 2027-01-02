package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.migration.service.ImportUploadScheduler;
import com.sairo.be.domain.migration.service.ImportUploadSplitter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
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
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.document-part-upload-enabled=true")
class ContractDocumentUploadIntegrationTest extends ContractIntegrationTestBase {

  private static final int PART = ImportLargeUploadPolicy.PART_BYTES;

  @MockitoSpyBean private InMemoryObjectStorage storage;
  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;

  private long contractId;
  private String url;

  @BeforeEach
  void createContract() throws Exception {
    jdbcTemplate.update("DELETE FROM deletion_pending_object");
    contractId = createJeonse(property, today().minusDays(5), today().plusDays(60));
    url = "/api/contracts/" + contractId + "/document-uploads";
  }

  private static byte[] pdf(int size) {
    byte[] content = new byte[size];
    Arrays.fill(content, (byte) ' ');
    byte[] head = "%PDF-1.4".getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(head, 0, content, 0, head.length);
    return content;
  }

  private ResultActions start(Cookie cookie, String fileName, long size, String sha256)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            url,
            "{\"fileName\":\""
                + fileName
                + "\",\"size\":"
                + size
                + ",\"sha256\":\""
                + sha256
                + "\"}",
            cookie));
  }

  private JsonNode started(byte[] content, String sha256) throws Exception {
    return AuthFlowSupport.json(
        start(ownerCookie, "계약서.PDF", content.length, sha256)
            .andExpect(status().isCreated())
            .andReturn());
  }

  private ResultActions part(Cookie cookie, long uploadId, int index, byte[] content)
      throws Exception {
    int from = index * PART;
    return mockMvc.perform(
        put(url + "/" + uploadId + "/parts/" + index)
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .content(Arrays.copyOfRange(content, from, Math.min(content.length, from + PART)))
            .cookie(cookie)
            .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE));
  }

  private ResultActions submit(String path, long uploadId, byte[] file) throws Exception {
    MockMultipartHttpServletRequestBuilder builder =
        multipart("/api/contracts/" + contractId + path);
    if (file != null) {
      builder.file(new MockMultipartFile("file", "a.pdf", "application/pdf", file));
    }
    long revision =
        getJson("/api/contracts/" + contractId, ownerCookie).get("currentRevisionId").longValue();
    builder
        .param("uploadId", String.valueOf(uploadId))
        .param("contractRevisionId", String.valueOf(revision))
        .param("documentType", "SALES_CONTRACT")
        .param("writtenDate", today().toString())
        .param("deliveredDate", today().toString())
        .param("piiReviewed", "true")
        .cookie(ownerCookie)
        .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
    return mockMvc.perform(builder);
  }

  @Test
  void 끊긴_조각부터_이어_보내_서류와_정정본으로_저장하고_조각은_지운다() throws Exception {
    byte[] content = pdf(PART + 10);
    JsonNode created = started(content, HmacSupport.sha256Hex(content));
    long id = created.get("uploadId").longValue();
    assertThat(created.get("partCount").asInt()).isEqualTo(2);
    part(ownerCookie, id, 1, content).andExpect(status().isNoContent());
    part(ownerCookie, id, 1, content).andExpect(status().isNoContent());
    assertError(submit("/documents", id, null), ErrorCode.INVALID_TRANSITION);

    JsonNode resumed = started(content, HmacSupport.sha256Hex(content));
    assertThat(resumed.get("uploadId").longValue()).isEqualTo(id);
    assertThat(resumed.get("receivedParts").toString()).isEqualTo("[1]");
    part(ownerCookie, id, 0, content).andExpect(status().isNoContent());
    assertError(submit("/documents", id, content), ErrorCode.INVALID_REQUEST);
    List<Boolean> deletedInTransaction = new ArrayList<>();
    doAnswer(
            call -> {
              deletedInTransaction.add(
                  TransactionSynchronizationManager.isActualTransactionActive());
              return call.callRealMethod();
            })
        .when(storage)
        .delete(anyString());
    long documentId =
        AuthFlowSupport.json(
                submit("/documents", id, null).andExpect(status().isCreated()).andReturn())
            .get("documentId")
            .longValue();

    String key =
        jdbcTemplate.queryForObject(
            "SELECT object_key FROM contract_document WHERE id = ?", String.class, documentId);
    assertThat(storage.find(key)).hasValueSatisfying(saved -> assertThat(saved).isEqualTo(content));
    verify(storage).put(eq(key), any(), anyString(), eq(ObjectStorage.PUT_LIMIT));
    String document = "/api/contracts/" + contractId + "/documents/" + documentId;
    mockMvc
        .perform(authedGet(document, ownerCookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.downloadUrl")
                .value(containsString("response-content-disposition=attachment")));
    assertError(
        mockMvc.perform(authedGet(document, cookieOf(newStaff(OfficeMembershipRole.OWNER)))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(longValue("SELECT count(*) FROM import_upload_part")).isZero();
    mockMvc
        .perform(authedGet(url + "/" + id, ownerCookie))
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertError(submit("/documents", id, null), ErrorCode.INVALID_TRANSITION);

    byte[] revised = pdf(20);
    long next = started(revised, HmacSupport.sha256Hex(revised)).get("uploadId").longValue();
    part(ownerCookie, next, 0, revised).andExpect(status().isNoContent());
    submit("/documents/" + documentId + "/revision", next, null).andExpect(status().isCreated());
    assertThat(longValue("SELECT count(*) FROM contract_document")).isEqualTo(2);
    assertThat(deletedInTransaction).containsExactly(false, false, false);
  }

  @Test
  void 다른_직원과_다른_사무소는_남의_올리기를_보거나_보낼_수_없다() throws Exception {
    byte[] content = pdf(20);
    long id = started(content, HmacSupport.sha256Hex(content)).get("uploadId").longValue();
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (Cookie cookie : new Cookie[] {agent, other}) {
      assertError(mockMvc.perform(authedGet(url + "/" + id, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(part(cookie, id, 0, content), ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(
        start(other, "a.pdf", 20, HmacSupport.sha256Hex(content)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(authedGet("/api/import-uploads/" + id, ownerCookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(longValue("SELECT count(*) FROM import_upload_part")).isZero();
  }

  @Test
  void 계약_상세가_나눠_올릴_수_있는지와_한도를_알려_준다() throws Exception {
    mockMvc
        .perform(authedGet("/api/contracts/" + contractId, ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.documentUpload.enabled").value(true))
        .andExpect(jsonPath("$.documentUpload.maxBytes").value(20971520))
        .andExpect(
            jsonPath(
                "$.documentUpload.extensions", Matchers.contains("jpeg", "jpg", "pdf", "png")));
  }

  @Test
  void 형식과_크기를_먼저_막고_내용이_다르면_저장하지_않으며_취소하면_새로_시작한다() throws Exception {
    byte[] content = pdf(20);
    String wrong = HmacSupport.sha256Hex(pdf(21));
    assertError(start(ownerCookie, "a.exe", 20, wrong), ErrorCode.INVALID_REQUEST);
    assertError(
        start(ownerCookie, "a.pdf", 20L * 1024 * 1024 + 1, wrong), ErrorCode.INVALID_REQUEST);
    assertError(start(ownerCookie, "a.pdf", 20, "ABC"), ErrorCode.INVALID_REQUEST);

    long id = started(content, wrong).get("uploadId").longValue();
    part(ownerCookie, id, 0, content).andExpect(status().isNoContent());
    assertError(submit("/documents", id, null), ErrorCode.INVALID_REQUEST);
    assertThat(longValue("SELECT count(*) FROM contract_document")).isZero();

    mockMvc
        .perform(
            delete(url + "/" + id)
                .cookie(ownerCookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .andExpect(status().isNoContent());
    assertThat(longValue("SELECT count(*) FROM import_upload_part")).isZero();
    assertThat(started(content, wrong).get("uploadId").longValue()).isNotEqualTo(id);
  }

  @Test
  void 하루_동안_이어지지_않은_조각은_지우고_끝난_기록도_하루_뒤에_지운다() throws Exception {
    byte[] content = pdf(20);
    long id = started(content, HmacSupport.sha256Hex(content)).get("uploadId").longValue();
    part(ownerCookie, id, 0, content).andExpect(status().isNoContent());
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());
    scheduler.purge();
    assertThat(longValue("SELECT count(*) FROM import_upload_part")).isEqualTo(1);

    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '25 hours'");
    scheduler.purge();
    assertThat(longValue("SELECT count(*) FROM import_upload_part")).isZero();
    assertThat(longValue("SELECT count(*) FROM import_upload WHERE status = 'CANCELLED'"))
        .isEqualTo(1);

    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '25 hours'");
    scheduler.purge();
    assertThat(longValue("SELECT count(*) FROM import_upload")).isZero();
  }

  private long uploaded(byte[] content) throws Exception {
    long id = started(content, HmacSupport.sha256Hex(content)).get("uploadId").longValue();
    part(ownerCookie, id, 0, content).andExpect(status().isNoContent());
    return id;
  }

  private List<String> stored() {
    var keys = ArgumentCaptor.forClass(String.class);
    verify(storage, atLeast(0))
        .put(keys.capture(), any(), anyString(), eq(ObjectStorage.PUT_LIMIT));
    return keys.getAllValues().stream().filter(key -> key.contains("/documents/")).toList();
  }

  private void cancelWhileStoring() {
    doAnswer(
            call -> {
              jdbcTemplate.update("UPDATE import_upload SET status = 'CANCELLED'");
              return call.callRealMethod();
            })
        .when(storage)
        .put(contains("/documents/"), any(), anyString(), eq(ObjectStorage.PUT_LIMIT));
  }

  @Test
  void 나눠_올린_서류를_등록하지_못하면_합쳐_둔_파일도_지운다() throws Exception {
    long id = uploaded(pdf(20));
    cancelWhileStoring();

    assertError(submit("/documents", id, null), ErrorCode.INVALID_TRANSITION);

    assertThat(stored()).hasSize(1);
    assertThat(storage.find(stored().getFirst())).isEmpty();
    assertThat(longValue("SELECT count(*) FROM contract_document")).isZero();
    assertThat(longValue("SELECT count(*) FROM deletion_pending_object")).isZero();
  }

  @Test
  void 합쳐_둔_파일을_바로_지우지_못하면_정리_작업이_지운다() throws Exception {
    long id = uploaded(pdf(20));
    cancelWhileStoring();
    doThrow(new IllegalStateException("DELETE failed"))
        .when(storage)
        .delete(contains("/documents/"));

    assertError(submit("/documents", id, null), ErrorCode.INVALID_TRANSITION);

    String key = stored().getFirst();
    assertThat(storage.find(key)).isPresent();
    doCallRealMethod().when(storage).delete(anyString());
    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();
    assertThat(storage.find(key)).isEmpty();
    assertThat(longValue("SELECT count(*) FROM deletion_pending_object")).isZero();
  }

  @Test
  void 서버가_멈춰_남은_예약은_등록된_서류를_남기고_등록되지_않은_파일만_지운다() throws Exception {
    long id = uploaded(pdf(20));
    submit("/documents", id, null).andExpect(status().isCreated());
    String registered =
        jdbcTemplate.queryForObject("SELECT object_key FROM contract_document", String.class);
    String lost = "contracts/" + contractId + "/documents/" + UUID.randomUUID() + ".pdf";
    storage.put(lost, pdf(20), "application/pdf");
    for (String key : List.of(registered, lost)) {
      jdbcTemplate.update(
          "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
              + " VALUES ('CONTRACT_DOCUMENT', ?, ?)",
          contractId,
          key);
    }

    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();

    assertThat(storage.find(registered)).isPresent();
    assertThat(storage.find(lost)).isEmpty();
    assertThat(longValue("SELECT count(*) FROM deletion_pending_object")).isZero();
  }

  @Test
  void 이미_같은_서류가_있으면_합친_파일을_저장소에_보내지_않는다() throws Exception {
    submit("/documents", uploaded(pdf(20)), null).andExpect(status().isCreated());
    long second = uploaded(pdf(21));

    assertError(submit("/documents", second, null), ErrorCode.DOCUMENT_VERSION_CONFLICT);

    assertThat(stored()).hasSize(1);
    assertThat(longValue("SELECT count(*) FROM import_upload WHERE status = 'UPLOADING'"))
        .isEqualTo(1);
  }

  @Test
  void 같은_사무소의_제출을_처리하는_동안에는_잠시_뒤에_다시_보내게_하고_조각은_남긴다() throws Exception {
    long first = uploaded(pdf(20));
    long second = uploaded(pdf(21));
    List<ResultActions> meanwhile = new ArrayList<>();
    doAnswer(
            call -> {
              if (meanwhile.isEmpty()) {
                meanwhile.add(submit("/documents", second, null));
              }
              return call.callRealMethod();
            })
        .when(storage)
        .find(contains("/uploads/" + first + "/"));

    submit("/documents", first, null).andExpect(status().isCreated());

    assertThat(meanwhile).hasSize(1);
    assertError(meanwhile.getFirst(), ErrorCode.RATE_LIMITED)
        .andExpect(header().string("Retry-After", "2"));
    verify(storage, never()).find(contains("/uploads/" + second + "/"));
    assertThat(longValue("SELECT count(*) FROM import_upload_part")).isEqualTo(1);
    assertError(submit("/documents", second, null), ErrorCode.DOCUMENT_VERSION_CONFLICT);
  }
}
