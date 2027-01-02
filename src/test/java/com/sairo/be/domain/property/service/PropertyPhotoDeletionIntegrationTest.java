package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.DeletionTargetService;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.ImportUploadScheduler;
import com.sairo.be.domain.migration.service.ImportUploadSplitter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class PropertyPhotoDeletionIntegrationTest extends PropertyIntegrationTestBase {

  private static final byte[] FILE = {1};

  @MockitoSpyBean private InMemoryObjectStorage storage;
  @Autowired private PendingFiles deletions;
  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;
  @Autowired private DeletionTargetService retention;

  private TestData.Staff owner;
  private Cookie cookie;
  private long propertyId;

  @BeforeEach
  void prepareProperty() throws Exception {
    jdbcTemplate.update("DELETE FROM deletion_pending_object");
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    propertyId = createProperty(cookie, "사진 삭제", categoryIdOf("OFFICETEL"));
  }

  private void upload() throws Exception {
    mockMvc
        .perform(
            photoUpload(
                "/api/properties/" + propertyId + "/photos",
                cookie,
                PhotoSanitizerTest.minimalPng(),
                "image/png",
                null))
        .andExpect(status().isCreated());
  }

  private List<Long> photoIds() {
    return jdbcTemplate.queryForList("SELECT id FROM property_photo ORDER BY id", Long.class);
  }

  private List<String> photoKeys() {
    return jdbcTemplate.queryForList(
        "SELECT object_key FROM property_photo ORDER BY id", String.class);
  }

  private void deletePhoto(long photoId) throws Exception {
    mockMvc
        .perform(deleteAs("/api/properties/" + propertyId + "/photos/" + photoId, cookie))
        .andExpect(status().isNoContent());
  }

  private void enqueue(long photoId, String key) {
    jdbcTemplate.update(
        "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
            + " VALUES ('PROPERTY_PHOTO', ?, ?)",
        photoId,
        key);
  }

  private static String key(long property, int photo) {
    return "properties/" + property + "/" + new UUID(0, photo) + ".jpg";
  }

  private int pending() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM deletion_pending_object WHERE target_type = 'PROPERTY_PHOTO'",
        Integer.class);
  }

  private void runBatch() {
    new PropertyPhotoDeletionScheduler(deletions, storage).deletePending();
  }

  @Test
  void 다른_사진이_같은_파일을_쓰면_남겨_두고_마지막_사진을_지울_때_지운다() throws Exception {
    upload();
    upload();
    String shared = photoKeys().getFirst();
    verify(storage).put(eq(shared), any(), anyString(), eq(ObjectStorage.PUT_LIMIT));
    jdbcTemplate.update("UPDATE property_photo SET object_key = ?", shared);
    List<Long> photos = photoIds();

    deletePhoto(photos.get(0));
    assertThat(storage.find(shared)).isPresent();
    runBatch();
    assertThat(storage.find(shared)).isPresent();
    assertThat(pending()).isZero();

    deletePhoto(photos.get(1));
    assertThat(storage.find(shared)).isEmpty();
    assertThat(pending()).isZero();
  }

  @Test
  void 다시_시도할_때도_살아_있는_사진이_쓰는_파일은_지우지_않는다() throws Exception {
    upload();
    String key = photoKeys().getFirst();
    enqueue(Long.MAX_VALUE, key);

    runBatch();

    assertThat(storage.find(key)).isPresent();
    assertThat(pending()).isZero();
  }

  private void contractCopy(String storageKey) {
    long integration =
        jdbcTemplate.queryForObject(
            "INSERT INTO integration_config (environment, provider, function_code,"
                + " secret_reference_id, masked_connection, retention_policy, contract_status,"
                + " consent_status) VALUES ('TEST', 'mail-provider', 'MAIL', 'secret-ref', 'm***',"
                + " '30일', 'PENDING', 'NOT_REQUIRED') RETURNING id",
            Long.class);
    long operator =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('photo-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
    jdbcTemplate.update(
        "INSERT INTO legal_provider_contract_copy (integration_id, document_kind, version_label,"
            + " storage_key, content_sha256, uploaded_by_operator_id)"
            + " VALUES (?, 'SERVICE_CONTRACT', 'v1', ?, ?, ?)",
        integration,
        storageKey,
        "a".repeat(64),
        operator);
  }

  @ParameterizedTest
  @ValueSource(strings = {"%s", "s3://private-bucket/%s", "/%S"})
  void 다시_시도할_때_계약서_사본이_쓰는_파일은_지우지_않는다(String form) {
    storage.put(key(1, 1), FILE, "image/png");
    storage.put(key(1, 2), FILE, "image/png");
    enqueue(1, key(1, 1));
    enqueue(2, key(1, 2));
    contractCopy(form.formatted(key(1, 1)));

    runBatch();

    assertThat(storage.find(key(1, 1))).isPresent();
    assertThat(storage.find(key(1, 2))).isEmpty();
    assertThat(pending()).isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {"%s", "s3://private-bucket/%s", "/%S"})
  void 사진을_지울_때도_계약서_사본이_쓰는_파일은_지우지_않는다(String form) throws Exception {
    upload();
    upload();
    List<String> keys = photoKeys();
    contractCopy(form.formatted(keys.getFirst()));

    for (long photo : photoIds()) {
      deletePhoto(photo);
    }

    assertThat(photoIds()).isEmpty();
    assertThat(storage.find(keys.get(0))).isPresent();
    assertThat(storage.find(keys.get(1))).isEmpty();
    assertThat(pending()).isZero();
  }

  @Test
  void 보존_기간이_끝난_계약서_사본의_파일은_사진이_쓰면_남기고_이름만_같은_사본이_있으면_지운다() throws Exception {
    upload();
    String shared = photoKeys().getFirst();
    String own = "provider/old/contract.pdf";
    storage.put(own, FILE, "application/pdf");
    contractCopy("provider/new/contract.pdf");
    for (String key : List.of(shared, own)) {
      jdbcTemplate.update(
          "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
              + " VALUES ('PROVIDER_CONTRACT_COPY', 0, ?)",
          key);
    }

    retention.deleteFiles("PROVIDER_CONTRACT_COPY", 0);

    assertThat(storage.find(shared)).isPresent();
    assertThat(storage.find(own)).isEmpty();
    assertThat(retention.hasPendingFiles("PROVIDER_CONTRACT_COPY", 0)).isFalse();
    deletePhoto(photoIds().getFirst());
    assertThat(storage.find(shared)).isEmpty();
  }

  @Test
  void 계속_지우지_못하는_파일은_간격을_늘려_열_번까지만_시도하고_사람이_보게_남긴다() {
    doThrow(new IllegalStateException("DELETE failed")).when(storage).delete(anyString());
    enqueue(1, key(1, 1));
    runBatch();
    assertThat(attempts()).isOne();
    assertThat(delayed("50 minutes", "70 minutes")).isTrue();

    for (int attempt = 2; attempt <= 12; attempt++) {
      jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
      runBatch();
      if (attempt == 9) {
        assertThat(delayed("23 hours", "25 hours")).isTrue();
      }
    }

    verify(storage, times(PendingFiles.MAX_ATTEMPTS)).delete(key(1, 1));
    assertThat(attempts()).isEqualTo(PendingFiles.MAX_ATTEMPTS);
    assertThat(pending()).isOne();
  }

  private int attempts() {
    return jdbcTemplate.queryForObject(
        "SELECT attempt_count FROM deletion_pending_object", Integer.class);
  }

  private boolean delayed(String least, String most) {
    return jdbcTemplate.queryForObject(
        "SELECT next_attempt_at BETWEEN now() + ?::interval AND now() + ?::interval"
            + " FROM deletion_pending_object",
        Boolean.class,
        least,
        most);
  }

  @Test
  void 바로_지운_파일은_다시_지우지_않는다() throws Exception {
    upload();
    String key = photoKeys().getFirst();

    deletePhoto(photoIds().getFirst());
    runBatch();

    assertThat(storage.find(key)).isEmpty();
    assertThat(pending()).isZero();
    verify(storage, times(1)).delete(key);
  }

  @Test
  void 앞의_열_건이_계속_실패해도_뒤의_파일은_지우고_실패한_건은_나중에_다시_한다() {
    doThrow(new IllegalStateException("DELETE failed"))
        .when(storage)
        .delete(startsWith("properties/1/"));
    for (int photo = 1; photo <= 10; photo++) {
      enqueue(photo, key(1, photo));
    }
    storage.put(key(2, 11), FILE, "image/png");
    enqueue(11, key(2, 11));

    runBatch();
    assertThat(storage.find(key(2, 11))).isEmpty();
    runBatch();
    verify(storage, times(1)).delete(key(1, 1));
    assertThat(pending()).isEqualTo(10);

    doCallRealMethod().when(storage).delete(anyString());
    jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
    runBatch();
    assertThat(pending()).isZero();
  }

  @Test
  void 서버가_만든_사진_이름이_아니면_지우지_않고_대기에_남긴다() throws Exception {
    String name = new UUID(0, 1).toString();
    List<String> foreign =
        List.of(
            "contracts/1/" + name + ".pdf",
            "office-registration/1/" + name + ".jpg",
            "properties/part",
            "properties/1/uploads/2/" + name,
            "properties/1/" + name,
            "properties/1/" + name + ".pdf",
            "properties/1/" + name + ".jpg/copy",
            "properties/1/" + name.toUpperCase() + "A.jpg",
            "properties//" + name + ".jpg",
            "backup/properties/1/" + name + ".jpg");
    for (int photo = 0; photo < foreign.size(); photo++) {
      storage.put(foreign.get(photo), FILE, "image/png");
      enqueue(photo, foreign.get(photo));
    }
    upload();
    jdbcTemplate.update("UPDATE property_photo SET object_key = ?", foreign.getFirst());

    deletePhoto(photoIds().getFirst());
    runBatch();
    jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
    runBatch();

    assertThat(foreign).allSatisfy(key -> assertThat(storage.find(key)).isPresent());
    assertThat(pending()).isEqualTo(foreign.size() + 1);
  }

  @Test
  void 대기_행이_잠겨_있어도_정리가_끝나고_뒤의_파일은_지운다() throws Exception {
    storage.put(key(1, 1), FILE, "image/png");
    storage.put(key(1, 2), FILE, "image/png");
    enqueue(1, key(1, 1));
    enqueue(2, key(1, 2));
    jdbcTemplate.update(
        "UPDATE deletion_pending_object SET next_attempt_at = now() - interval '1 hour'"
            + " WHERE target_id = 1");
    try (var worker = Executors.newSingleThreadExecutor();
        var holder = jdbcTemplate.getDataSource().getConnection()) {
      holder.setAutoCommit(false);
      try (var statement = holder.createStatement()) {
        statement.execute("SELECT 1 FROM deletion_pending_object WHERE target_id = 1 FOR UPDATE");
        worker.submit(this::runBatch).get(20, TimeUnit.SECONDS);
        assertThat(pending()).isOne();
        assertThat(storage.find(key(1, 2))).isEmpty();
      } finally {
        holder.rollback();
        holder.setAutoCommit(true);
      }
    }
    runBatch();
    assertThat(pending()).isZero();
  }

  @Test
  void 한_번에_이백_건까지만_지우고_나머지는_다음에_이어서_지운다() {
    jdbcTemplate.update(
        "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
            + " SELECT 'PROPERTY_PHOTO', n, 'properties/1/' || gen_random_uuid() || '.jpg'"
            + " FROM generate_series(1, 201) n");

    runBatch();
    assertThat(pending()).isOne();
    runBatch();
    assertThat(pending()).isZero();
  }

  @Test
  void 정한_시간이_지나면_새로_지우지_않고_나머지를_남긴다() {
    doAnswer(
            call -> {
              Thread.sleep(60);
              return null;
            })
        .when(storage)
        .delete(startsWith("properties/1/"));
    for (int photo = 1; photo <= 10; photo++) {
      enqueue(photo, key(1, photo));
    }

    new PropertyPhotoDeletionScheduler(deletions, storage, Duration.ofMillis(100)).deletePending();

    verify(storage, atMost(2)).delete(startsWith("properties/1/"));
    assertThat(pending()).isBetween(8, 9);
    runBatch();
    assertThat(pending()).isZero();
  }

  @Test
  void 임시저장_매물을_지울_때_저장소가_실패해도_모든_사진을_나중에_지운다() throws Exception {
    upload();
    upload();
    upload();
    List<String> keys = photoKeys();
    doThrow(new IllegalStateException("DELETE failed")).when(storage).delete(anyString());

    mockMvc
        .perform(deleteAs("/api/properties/" + propertyId, cookie))
        .andExpect(status().isNoContent());

    assertThat(photoIds()).isEmpty();
    assertThat(pending()).isEqualTo(3);
    doCallRealMethod().when(storage).delete(anyString());
    runBatch();
    assertThat(keys).allSatisfy(key -> assertThat(storage.find(key)).isEmpty());
    assertThat(pending()).isZero();
  }

  @Test
  void 앞의_조각_정리가_계속_실패해도_뒤의_조각을_지운다() {
    String last = partKey(21);
    doThrow(new IllegalStateException("DELETE failed"))
        .when(storage)
        .delete(argThat(key -> !last.equals(key)));
    for (int upload = 1; upload <= 21; upload++) {
      String key = partKey(upload);
      storage.put(key, FILE, "application/octet-stream");
      jdbcTemplate.update(
          "WITH cancelled AS (INSERT INTO import_upload (kind, subject_id, user_id, file_name,"
              + " file_size, file_sha256, part_bytes, part_count, status, created_at, updated_at)"
              + " VALUES ('PROPERTY_PHOTO', ?, ?, 'file.jpg', 1, ?, 1, 1, 'CANCELLED', now(), now()"
              + " - interval '1 hour') RETURNING id) INSERT INTO import_upload_part (upload_id,"
              + " part_no, object_key, part_sha256, created_at) SELECT id, 0, ?, ?, now() FROM"
              + " cancelled",
          propertyId,
          owner.principal().userId(),
          "a".repeat(64),
          key,
          "a".repeat(64));
    }

    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();

    assertThat(storage.find(last)).isEmpty();
    assertThat(pendingParts()).hasSize(20).doesNotContain(last);
  }

  private static String partKey(int part) {
    return "properties/1/uploads/1/" + new UUID(0, part);
  }

  private List<String> pendingParts() {
    return jdbcTemplate.queryForList(
        "SELECT object_key FROM deletion_pending_object WHERE target_type = 'UPLOAD_PART'",
        String.class);
  }

  private long cancelledUpload(String... keys) {
    long upload =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_upload (kind, subject_id, user_id, file_name, file_size,"
                + " file_sha256, part_bytes, part_count, status, created_at, updated_at) VALUES"
                + " ('PROPERTY_PHOTO', ?, ?, 'file.jpg', ?, ?, 1, ?, 'CANCELLED', now(), now()"
                + " - interval '1 hour') RETURNING id",
            Long.class,
            propertyId,
            owner.principal().userId(),
            keys.length,
            "a".repeat(64),
            keys.length);
    for (int part = 0; part < keys.length; part++) {
      storage.put(keys[part], FILE, "application/octet-stream");
      jdbcTemplate.update(
          "INSERT INTO import_upload_part (upload_id, part_no, object_key, part_sha256, created_at)"
              + " VALUES (?, ?, ?, ?, now())",
          upload,
          part,
          keys[part],
          "a".repeat(64));
    }
    return upload;
  }

  @Test
  void 첫_조각을_계속_지우지_못해도_같은_올리기의_뒤_조각은_지운다() {
    doThrow(new IllegalStateException("DELETE failed")).when(storage).delete(partKey(0));
    cancelledUpload(partKey(0), partKey(1), partKey(2));

    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();

    assertThat(storage.find(partKey(1))).isEmpty();
    assertThat(storage.find(partKey(2))).isEmpty();
    assertThat(pendingParts()).containsExactly(partKey(0));
  }

  @Test
  void 지우지_못한_조각만_한_시간_뒤로_미루고_그동안_다시_시도하지_않는다() {
    doThrow(new IllegalStateException("DELETE failed")).when(storage).delete(partKey(0));
    cancelledUpload(partKey(0), partKey(1));
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());

    scheduler.purge();
    scheduler.purge();

    verify(storage, times(1)).delete(partKey(0));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT attempt_count = 1 AND next_attempt_at > now() + interval '50 minutes'"
                    + " FROM deletion_pending_object WHERE object_key = ?",
                Boolean.class,
                partKey(0)))
        .isTrue();

    doCallRealMethod().when(storage).delete(anyString());
    jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
    scheduler.purge();
    assertThat(storage.find(partKey(0))).isEmpty();
    assertThat(pendingParts()).isEmpty();
  }

  @Test
  void 등록된_사진이_같은_파일을_쓰면_조각_기록만_지우고_파일은_남긴다() {
    cancelledUpload(partKey(0), partKey(1));
    jdbcTemplate.update(
        "INSERT INTO property_photo (property_id, object_key) VALUES (?, ?)",
        propertyId,
        partKey(0));

    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();

    assertThat(storage.find(partKey(0))).isPresent();
    assertThat(storage.find(partKey(1))).isEmpty();
    assertThat(pendingParts()).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM import_upload_part", Integer.class))
        .isZero();
  }

  @Test
  void 한_올리기가_잠겨_있어도_기한이_지난_다른_올리기는_취소하고_조각을_지운다() throws Exception {
    long busy = cancelledUpload(partKey(0));
    long expired = cancelledUpload(partKey(1));
    jdbcTemplate.update(
        "UPDATE import_upload SET status = 'UPLOADING', updated_at = now() - interval '3 days'");
    try (var worker = Executors.newSingleThreadExecutor();
        var holder = jdbcTemplate.getDataSource().getConnection()) {
      holder.setAutoCommit(false);
      try (var statement = holder.createStatement()) {
        statement.execute("SELECT 1 FROM import_upload WHERE id = " + busy + " FOR UPDATE");
        worker
            .submit(new ImportUploadScheduler(uploads, splitter, Clock.systemUTC())::purge)
            .get(30, TimeUnit.SECONDS);
      } finally {
        holder.rollback();
        holder.setAutoCommit(true);
      }
    }

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT id FROM import_upload WHERE status = 'CANCELLED'", Long.class))
        .containsExactly(expired);
    assertThat(storage.find(partKey(0))).isPresent();
    assertThat(storage.find(partKey(1))).isEmpty();
  }

  @Test
  void 한_올리기의_조각을_옮기지_못하고_미루는_기록까지_실패해도_다음_올리기의_조각을_지운다() throws Exception {
    long first = cancelledUpload(partKey(0));
    cancelledUpload(partKey(1));
    ImportUploadRepository locked = mock(ImportUploadRepository.class, delegatesTo(uploads));
    doThrow(new CannotAcquireLockException("lock timeout"))
        .when(locked)
        .postponeCleanup(anyLong(), any());

    try (var worker = Executors.newSingleThreadExecutor();
        var holder = jdbcTemplate.getDataSource().getConnection()) {
      holder.setAutoCommit(false);
      try (var statement = holder.createStatement()) {
        statement.execute(
            "SELECT 1 FROM import_upload_part WHERE upload_id = " + first + " FOR UPDATE");
        worker
            .submit(new ImportUploadScheduler(locked, splitter, Clock.systemUTC())::purge)
            .get(30, TimeUnit.SECONDS);
      } finally {
        holder.rollback();
        holder.setAutoCommit(true);
      }
    }

    verify(locked).postponeCleanup(eq(first), any());
    assertThat(storage.find(partKey(0))).isPresent();
    assertThat(storage.find(partKey(1))).isEmpty();
  }
}
