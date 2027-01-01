package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.migration.service.ImportUploadScheduler;
import com.sairo.be.domain.migration.service.ImportUploadSplitter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.dto.response.PropertyPhotoResponse;
import com.sairo.be.domain.property.service.PhotoCompletionSlots;
import com.sairo.be.domain.property.service.PhotoSanitizerTest;
import com.sairo.be.domain.property.service.PropertyPhotoPartUploadService;
import com.sairo.be.domain.property.service.PropertyPhotoService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PartUploads;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.property-photo-part-upload-enabled=true",
      "sairo.document-part-upload-enabled=true",
      "sairo.part-upload-receive-slots=1"
    })
class PropertyPhotoPartUploadIntegrationTest extends PropertyIntegrationTestBase {

  private static final int PART = ImportLargeUploadPolicy.PART_BYTES;
  private static final String BODY = "{\"description\":\"거실\",\"sortOrder\":7}";

  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;
  @Autowired private PartUploads parts;
  @Autowired private PropertyPhotoService photos;
  @Autowired private IdempotentRequests idempotency;
  @Autowired private ObjectMapper mapper;
  @Autowired private PhotoCompletionSlots completions;
  @Autowired private PendingFiles pendingFiles;
  @Autowired private PlatformTransactionManager transactions;

  private TestData.Staff owner;
  private Cookie cookie;
  private long propertyId;
  private String url;

  @BeforeEach
  void prepareProperty() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    propertyId = createProperty(cookie, "이어 올리기", categoryIdOf("OFFICETEL"));
    url = "/api/properties/" + propertyId + "/photo-uploads";
  }

  private static byte[] jpeg(int size) throws Exception {
    return Arrays.copyOf(PhotoSanitizerTest.jpegWithExif(), size);
  }

  private ResultActions start(Cookie as, String fileName, long size, String sha256)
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
            as));
  }

  private JsonNode started(byte[] content) throws Exception {
    return AuthFlowSupport.json(
        start(cookie, "IMG_1.JPG", content.length, HmacSupport.sha256Hex(content))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private ResultActions part(Cookie as, long uploadId, int index, byte[] content) throws Exception {
    int from = index * PART;
    return mockMvc.perform(
        withSession(
            put(url + "/" + uploadId + "/parts/" + index)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(Arrays.copyOfRange(content, from, Math.min(content.length, from + PART))),
            as));
  }

  private ResultActions complete(Cookie as, long uploadId) throws Exception {
    return mockMvc.perform(jsonPostAs(url + "/" + uploadId + "/complete", BODY, as));
  }

  private int count(String table) {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }

  @Test
  void 끊긴_조각부터_이어_보내_한_번만_등록하고_위치_정보와_조각을_남기지_않는다() throws Exception {
    byte[] content = jpeg(PART + 10);
    JsonNode created = started(content);
    long id = created.get("uploadId").longValue();
    assertThat(created.get("partCount").asInt()).isEqualTo(2);
    assertThat(OffsetDateTime.parse(created.get("expiresAt").asString()).toInstant())
        .isBefore(Instant.now().plus(Duration.ofMinutes(61)));
    part(cookie, id, 1, content).andExpect(status().isNoContent());
    part(cookie, id, 1, content).andExpect(status().isNoContent());
    assertError(complete(cookie, id), ErrorCode.INVALID_TRANSITION);

    JsonNode resumed = started(content);
    assertThat(resumed.get("uploadId").longValue()).isEqualTo(id);
    assertThat(resumed.get("receivedParts").toString()).isEqualTo("[1]");
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    JsonNode photo =
        AuthFlowSupport.json(complete(cookie, id).andExpect(status().isCreated()).andReturn());

    assertThat(photo.get("description").asString()).isEqualTo("거실");
    assertThat(photo.get("sortOrder").intValue()).isEqualTo(7);
    assertThat(objectStorage.find(photo.get("objectKey").asString()).orElseThrow())
        .isEqualTo(PhotoSanitizerTest.jpegWithoutExif());
    assertThat(count("import_upload_part")).isZero();
    mockMvc
        .perform(authedGet(url + "/" + id, cookie))
        .andExpect(jsonPath("$.status").value("COMPLETED"));

    JsonNode replay =
        AuthFlowSupport.json(complete(cookie, id).andExpect(status().isCreated()).andReturn());
    assertThat(replay.get("photoId")).isEqualTo(photo.get("photoId"));
    assertThat(count("property_photo")).isOne();
    assertThat(propertyVersion(propertyId)).isEqualTo(2);

    mockMvc
        .perform(
            deleteAs(
                "/api/properties/" + propertyId + "/photos/" + photo.get("photoId").longValue(),
                cookie))
        .andExpect(status().isNoContent());
    assertError(complete(cookie, id), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(count("property_photo")).isZero();
  }

  @Test
  void 다른_직원과_다른_사무소와_권한_없는_직원은_남의_올리기를_쓸_수_없다() throws Exception {
    byte[] content = jpeg(5_000);
    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (Cookie denied : new Cookie[] {agent, other}) {
      assertError(mockMvc.perform(authedGet(url + "/" + id, denied)), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(part(denied, id, 0, content), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(complete(denied, id), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(withSession(delete(url + "/" + id), denied)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(start(other, "a.jpg", 10, "a".repeat(64)), ErrorCode.RESOURCE_NOT_FOUND);
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    assertError(start(deputy, "a.jpg", 10, "a".repeat(64)), ErrorCode.FORBIDDEN);
    assertError(complete(deputy, id), ErrorCode.FORBIDDEN);
    assertThat(count("property_photo")).isZero();
  }

  @Test
  void 형식과_크기와_내용이_맞지_않거나_매물이_보관되면_등록하지_않는다() throws Exception {
    byte[] content = jpeg(5_000);
    String hash = HmacSupport.sha256Hex(content);
    assertError(start(cookie, "a.pdf", 10, hash), ErrorCode.INVALID_REQUEST);
    assertError(start(cookie, "a.jpg", 10L * 1024 * 1024 + 1, hash), ErrorCode.INVALID_REQUEST);

    byte[] text = "사진이 아닌 내용".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    long broken = started(text).get("uploadId").longValue();
    part(cookie, broken, 0, text).andExpect(status().isNoContent());
    assertError(complete(cookie, broken), ErrorCode.INVALID_REQUEST);

    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    archive(propertyId);
    assertError(part(cookie, id, 0, content), ErrorCode.PROPERTY_ARCHIVED);
    assertError(complete(cookie, id), ErrorCode.PROPERTY_ARCHIVED);
    assertThat(count("property_photo")).isZero();
  }

  @Test
  void 한_시간_동안_이어지지_않은_사진_조각만_먼저_지운다() throws Exception {
    byte[] content = jpeg(5_000);
    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    String key =
        jdbcTemplate.queryForObject("SELECT object_key FROM import_upload_part", String.class);
    jdbcTemplate.update(
        "INSERT INTO import_upload (kind, subject_id, user_id, file_name, file_size, file_sha256,"
            + " part_bytes, part_count, created_at, updated_at) VALUES ('REGISTRATION_EVIDENCE', 1,"
            + " ?, 'file.pdf', 10, ?, 10, 1, now(), now())",
        owner.principal().userId(),
        "a".repeat(64));
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());
    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '50 minutes'");
    scheduler.purge();
    assertThat(objectStorage.find(key)).isPresent();

    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '61 minutes'");
    scheduler.purge();

    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(count("import_upload_part")).isZero();
    assertError(complete(cookie, id), ErrorCode.INVALID_TRANSITION);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM import_upload WHERE kind = 'REGISTRATION_EVIDENCE'",
                String.class))
        .isEqualTo("UPLOADING");
  }

  private PropertyPhotoPartUploadService afterRead(Runnable action) {
    PartUploads interrupted = mock(PartUploads.class, delegatesTo(parts));
    doAnswer(
            call -> {
              MultipartFile file = parts.read(call.getArgument(0), call.getArgument(1));
              action.run();
              return file;
            })
        .when(interrupted)
        .read(any(), anyLong());
    return new PropertyPhotoPartUploadService(
        interrupted, photos, idempotency, mapper, completions);
  }

  private PropertyPhotoResponse complete(PropertyPhotoPartUploadService service, long uploadId) {
    return service.complete(owner.principal(), propertyId, uploadId, "거실", 7);
  }

  private long uploaded(int existingPhotos) throws Exception {
    for (int photo = 1; photo <= existingPhotos; photo++) {
      jdbcTemplate.update(
          "INSERT INTO property_photo (property_id, object_key, sort_order) VALUES (?, ?, ?)",
          propertyId,
          "properties/" + propertyId + "/" + photo,
          photo);
    }
    byte[] content = jpeg(5_000);
    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    return id;
  }

  @Test
  void 열아홉_장에서_같은_완료_요청이_먼저_끝나도_뒤의_요청은_같은_사진을_받는다() throws Exception {
    long id = uploaded(19);
    var first = new AtomicReference<PropertyPhotoResponse>();
    var plain = afterRead(() -> {});

    PropertyPhotoResponse second = complete(afterRead(() -> first.set(complete(plain, id))), id);

    assertThat(second.photoId()).isEqualTo(first.get().photoId());
    assertThat(count("property_photo")).isEqualTo(20);
    assertThat(objectStorage.find(first.get().objectKey())).isPresent();
  }

  @Test
  void 열아홉_장에서_같은_완료_요청_두_개가_동시에_끝나도_한_장만_늘고_둘_다_같은_사진을_받는다() throws Exception {
    long id = uploaded(19);
    var bothRead = new CyclicBarrier(2);
    var service =
        afterRead(
            () -> {
              try {
                bothRead.await(10, TimeUnit.SECONDS);
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            });
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> complete(service, id));
      var second = pool.submit(() -> complete(service, id));
      assertThat(second.get(20, TimeUnit.SECONDS).photoId())
          .isEqualTo(first.get(20, TimeUnit.SECONDS).photoId());
    }
    assertThat(count("property_photo")).isEqualTo(20);
    assertThat(count("import_upload_part")).isZero();
  }

  @Test
  void 스무_장이_찬_매물에는_다른_올리기를_완료해도_등록하지_않는다() throws Exception {
    long id = uploaded(19);
    uploadedPhoto();
    assertError(complete(cookie, id), ErrorCode.INVALID_REQUEST)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("file"))
        .andExpect(jsonPath("$.fieldErrors[0].code").value("OUT_OF_RANGE"));
    assertThat(count("property_photo")).isEqualTo(20);
  }

  private void uploadedPhoto() {
    jdbcTemplate.update(
        "INSERT INTO property_photo (property_id, object_key) VALUES (?, 'properties/last')",
        propertyId);
  }

  @Test
  void 완료하는_사이에_취소하거나_기한이_지나_정리되면_사진을_등록하지_않는다() throws Exception {
    PartUploads.Target target =
        new PartUploads.Target(
            PartUploads.Kind.PROPERTY_PHOTO,
            propertyId,
            owner.principal().userId(),
            owner.principal().officeId(),
            owner.principal().membershipId());
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());
    uploaded(0);
    for (Runnable interruption :
        new Runnable[] {
          () -> parts.cancel(target, latestUpload()),
          () -> {
            jdbcTemplate.update(
                "UPDATE import_upload SET updated_at = now() - interval '61 minutes'");
            scheduler.purge();
          }
        }) {
      long id = latestUpload();
      assertThatThrownBy(() -> complete(afterRead(interruption), id))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_TRANSITION));
      assertThat(count("property_photo")).isZero();
      assertThat(count("import_upload_part")).isZero();
      assertThat(propertyVersion(propertyId)).isEqualTo(1);
      uploaded(0);
    }
  }

  @Test
  void 취소와_기한_정리가_동시에_돌아도_조각과_파일을_남기지_않는다() throws Exception {
    long id = uploaded(0);
    String key =
        jdbcTemplate.queryForObject("SELECT object_key FROM import_upload_part", String.class);
    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '61 minutes'");
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());
    var both = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var cancelled =
          pool.submit(
              () -> {
                both.await(10, TimeUnit.SECONDS);
                return mockMvc
                    .perform(withSession(delete(url + "/" + id), cookie))
                    .andReturn()
                    .getResponse()
                    .getStatus();
              });
      var purged =
          pool.submit(
              () -> {
                both.await(10, TimeUnit.SECONDS);
                scheduler.purge();
                return null;
              });
      assertThat(cancelled.get(20, TimeUnit.SECONDS)).isEqualTo(204);
      purged.get(20, TimeUnit.SECONDS);
    }
    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(count("import_upload_part")).isZero();
    assertThat(jdbcTemplate.queryForObject("SELECT status FROM import_upload", String.class))
        .isEqualTo("CANCELLED");
  }

  private long latestUpload() {
    return jdbcTemplate.queryForObject("SELECT max(id) FROM import_upload", Long.class);
  }

  @Test
  void 동시에_받는_조각_수를_넘으면_본문을_읽지_않고_잠시_뒤에_다시_보내게_한다() throws Exception {
    byte[] content = jpeg(5_000);
    long photo = started(content).get("uploadId").longValue();
    PartUploads.Target photoTarget =
        new PartUploads.Target(
            PartUploads.Kind.PROPERTY_PHOTO,
            propertyId,
            owner.principal().userId(),
            owner.principal().officeId(),
            owner.principal().membershipId());
    PartUploads.Target documentTarget =
        new PartUploads.Target(
            PartUploads.Kind.CONTRACT_DOCUMENT,
            1,
            owner.principal().userId(),
            owner.principal().officeId(),
            owner.principal().membershipId());
    long document =
        parts
            .start(
                documentTarget,
                new PartUploads.Start(
                    "a.pdf", (long) content.length, HmacSupport.sha256Hex(content)))
            .uploadId();
    var unread = new ByteArrayInputStream(content);
    var asked = new AtomicBoolean();
    var rejected = new AtomicReference<BusinessException>();
    InputStream slow =
        new ByteArrayInputStream(content) {
          @Override
          public synchronized int read(byte[] buffer, int offset, int length) {
            if (asked.compareAndSet(false, true)) {
              try {
                parts.receive(documentTarget, document, 0, unread, content.length);
              } catch (BusinessException e) {
                rejected.set(e);
              }
            }
            return super.read(buffer, offset, length);
          }
        };

    parts.receive(photoTarget, photo, 0, slow, content.length);

    assertThat(rejected.get()).isNotNull();
    assertThat(rejected.get().getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
    assertThat(rejected.get().getDetails()).containsEntry("retryAfterSeconds", 2L);
    assertThat(unread.available()).isEqualTo(content.length);
    assertThat(parts.progress(photoTarget, photo).receivedParts()).containsExactly(0);
    parts.receive(documentTarget, document, 0, unread, content.length);
    assertThat(parts.progress(documentTarget, document).receivedParts()).containsExactly(0);
  }

  @Test
  void 정리_작업이_돌기_전이라도_한_시간이_지난_올리기는_이어_받지_않는다() throws Exception {
    byte[] content = jpeg(5_000);
    long id = started(content).get("uploadId").longValue();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    jdbcTemplate.update("UPDATE import_upload SET updated_at = now() - interval '61 minutes'");

    assertError(part(cookie, id, 0, content), ErrorCode.INVALID_TRANSITION);
    assertError(complete(cookie, id), ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(authedGet(url + "/" + id, cookie))
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.expiresAt").isEmpty());
    assertThat(started(content).get("uploadId").longValue()).isNotEqualTo(id);
    assertThat(count("property_photo")).isZero();
  }

  @Test
  void 완료_자리가_모두_쓰이면_잠시_뒤에_다시_완료하게_한다() throws Exception {
    long id = uploaded(0);
    completions.acquire();
    completions.acquire();
    try {
      assertError(complete(cookie, id), ErrorCode.RATE_LIMITED)
          .andExpect(header().string("Retry-After", "2"));
    } finally {
      completions.release();
      completions.release();
    }
    complete(cookie, id).andExpect(status().isCreated());
  }

  @Test
  void 조각을_저장한_뒤_커밋_응답이_끊겨도_파일을_남겨_다시_보내면_완료된다() throws Exception {
    byte[] content = jpeg(5_000);
    long id = started(content).get("uploadId").longValue();
    String key = "properties/" + propertyId + "/uploads/" + id + "/" + UUID.randomUUID();
    TransactionTemplate interrupted =
        new TransactionTemplate(transactions) {
          @Override
          public <T> T execute(TransactionCallback<T> action) {
            super.execute(action);
            throw new DataAccessResourceFailureException("COMMIT response lost");
          }
        };

    assertThatThrownBy(
            () ->
                new PendingFileCleaner(pendingFiles, objectStorage)
                    .storeUploadPart(
                        id,
                        key,
                        content,
                        interrupted,
                        () ->
                            jdbcTemplate.update(
                                    "INSERT INTO import_upload_part (upload_id, part_no,"
                                        + " object_key, part_sha256, created_at)"
                                        + " VALUES (?, 0, ?, ?, now())",
                                    id,
                                    key,
                                    HmacSupport.sha256Hex(content))
                                == 1))
        .isInstanceOf(DataAccessResourceFailureException.class);

    assertThat(objectStorage.find(key)).isPresent();
    part(cookie, id, 0, content).andExpect(status().isNoContent());
    complete(cookie, id).andExpect(status().isCreated());
    assertThat(count("deletion_pending_object WHERE target_type = 'UPLOAD_PART'")).isZero();
  }
}
