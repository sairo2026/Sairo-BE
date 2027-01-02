package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.repository.PartUploadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.PartUploads.Kind;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class NewUploadKindRowsTest extends PropertyIntegrationTestBase {

  @Autowired private ImportUploadRepository uploads;
  @Autowired private PartUploadRepository partUploads;
  @Autowired private ImportUploadSplitter splitter;

  private long upload(String kind, long userId, String status, String age) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO import_upload (kind, subject_id, user_id, file_name, file_size,"
            + " file_sha256, part_bytes, part_count, status, created_at, updated_at)"
            + " VALUES (?, 7, ?, 'file.pdf', 1, ?, 1, 1, ?, now(), now() - ?::interval)"
            + " RETURNING id",
        Long.class,
        kind,
        userId,
        "a".repeat(64),
        status,
        age);
  }

  private String part(long uploadId, String uuid) {
    String key = "import-batches/7/uploads/" + uploadId + "/" + uuid;
    objectStorage.put(key, new byte[] {1}, "application/octet-stream");
    jdbcTemplate.update(
        "INSERT INTO import_upload_part (upload_id, part_no, object_key, part_sha256, created_at)"
            + " VALUES (?, 0, ?, ?, now())",
        uploadId,
        key,
        "a".repeat(64));
    return key;
  }

  private List<String> statuses(long uploadId) {
    return jdbcTemplate.queryForList(
        "SELECT status FROM import_upload WHERE id = ?", String.class, uploadId);
  }

  private void purge() {
    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();
  }

  @Test
  void V180이_적용된_표에서_돈다() {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE success AND version = '180'",
                Integer.class))
        .isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"SUPPORT_ATTACHMENT", "OPERATOR_SUPPORT_ATTACHMENT"})
  void 이전_판의_정리_작업이_새_종류의_행과_조각을_오류_없이_치운다(String kind) {
    long userId = newStaff(OfficeMembershipRole.OWNER).principal().userId();
    long active = upload(kind, userId, "UPLOADING", "1 minute");
    String activeKey = part(active, "00000000-0000-0000-0000-000000000001");
    long idle = upload(kind, userId, "UPLOADING", "3 days");
    String idleKey = part(idle, "00000000-0000-0000-0000-000000000002");
    long completed = upload(kind, userId, "COMPLETED", "3 days");
    String unregistered = "import-batches/7/uploads/99/00000000-0000-0000-0000-000000000003";
    objectStorage.put(unregistered, new byte[] {1}, "application/octet-stream");
    jdbcTemplate.update(
        "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
            + " VALUES ('UPLOAD_PART', 99, ?)",
        unregistered);

    purge();

    assertThat(statuses(active)).containsExactly("UPLOADING");
    assertThat(objectStorage.find(activeKey)).isPresent();
    assertThat(statuses(idle)).containsExactly("CANCELLED");
    assertThat(objectStorage.find(idleKey)).isEmpty();
    assertThat(statuses(completed)).isEmpty();
    assertThat(objectStorage.find(unregistered)).isEmpty();

    jdbcTemplate.update(
        "UPDATE import_upload SET updated_at = now() - interval '3 days' WHERE id = ?", idle);
    purge();
    assertThat(statuses(idle)).isEmpty();
    for (Kind known : Kind.values()) {
      assertThat(
              partUploads.countOpen(known, userId, Instant.now().minusSeconds(3600)))
          .isEqualTo(known == Kind.PROPERTY_PHOTO ? 0 : 1);
    }
  }
}
