package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ImportUploadCleanupIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;

  private List<Integer> leftover() {
    return jdbcTemplate.queryForList(
        "SELECT part_no FROM import_upload_part ORDER BY part_no", Integer.class);
  }

  @Test
  void 조각을_지우다_시간이_다_되면_지운_조각만_빼고_다음에_이어서_지운다() {
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_upload (kind, subject_id, user_id, file_name, file_size,"
                + " file_sha256, part_bytes, part_count, status, created_at, updated_at)"
                + " VALUES ('PROPERTY_PHOTO', 1, ?, 'file.jpg', 3, ?, 1, 3, 'CANCELLED', now(),"
                + " now()) RETURNING id",
            Long.class,
            newStaff(OfficeMembershipRole.OWNER).principal().userId(),
            "a".repeat(64));
    for (int part = 0; part < 3; part++) {
      objectStorage.put("cleanup/" + part, new byte[] {1}, "application/octet-stream");
      jdbcTemplate.update(
          "INSERT INTO import_upload_part (upload_id, part_no, object_key, part_sha256, created_at)"
              + " VALUES (?, ?, ?, ?, now())",
          id,
          part,
          "cleanup/" + part,
          "a".repeat(64));
    }
    var checks = new AtomicInteger();

    assertThat(splitter.deleteParts(id, () -> checks.incrementAndGet() > 2)).isFalse();

    assertThat(leftover()).containsExactly(2);
    assertThat(objectStorage.find("cleanup/1")).isEmpty();
    assertThat(objectStorage.find("cleanup/2")).isPresent();

    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC(), Duration.ofNanos(-1)).purge();
    assertThat(leftover()).containsExactly(2);

    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();
    assertThat(leftover()).isEmpty();
    assertThat(objectStorage.find("cleanup/2")).isEmpty();
  }
}
