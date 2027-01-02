package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ImportUploadCleanupIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;
  @Autowired private PendingFiles pendingFiles;
  @Autowired private AutowireCapableBeanFactory beans;
  @Autowired private TransactionTemplate transaction;

  private List<Integer> leftover() {
    return jdbcTemplate.queryForList(
        "SELECT part_no FROM import_upload_part ORDER BY part_no", Integer.class);
  }

  private long upload(String status, String age) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO import_upload (kind, subject_id, user_id, file_name, file_size,"
            + " file_sha256, part_bytes, part_count, status, created_at, updated_at)"
            + " VALUES ('PROPERTY_PHOTO', 1, ?, 'file.jpg', 1, ?, 1, 1, ?, now(),"
            + " now() - ?::interval) RETURNING id",
        Long.class,
        newStaff(OfficeMembershipRole.OWNER).principal().userId(),
        "a".repeat(64),
        status,
        age);
  }

  @Test
  void 서버가_켜지면_올리기가_없어도_죽은_서버가_남긴_임시_파일을_지운다() throws Exception {
    Path directory = Path.of(System.getProperty("java.io.tmpdir"));
    Path left = directory.resolve("sairo-import-999999999-1.part");
    Path sameNumber =
        directory.resolve("sairo-import-" + ProcessHandle.current().pid() + "-999999999.part");
    Path used =
        directory.resolve(
            "sairo-import-"
                + ProcessHandle.current().parent().orElseThrow().pid()
                + "-999999999.part");
    Files.writeString(left, "x");
    Files.writeString(sameNumber, "x");
    Files.writeString(used, "x");
    try {
      beans.destroyBean(beans.createBean(ImportUploadSplitter.class));

      assertThat(left).doesNotExist();
      assertThat(sameNumber).doesNotExist();
      assertThat(used).exists();
    } finally {
      Files.deleteIfExists(left);
      Files.deleteIfExists(sameNumber);
      Files.deleteIfExists(used);
    }
  }

  @Test
  void 올리기_행이_잠겨_있어도_정리가_끝나고_남은_조각은_지운다() throws Exception {
    long busy = upload("UPLOADING", "3 days");
    long cancelled = upload("CANCELLED", "1 hour");
    objectStorage.put("cleanup/part", new byte[] {1}, "application/octet-stream");
    jdbcTemplate.update(
        "INSERT INTO import_upload_part (upload_id, part_no, object_key, part_sha256, created_at)"
            + " VALUES (?, 0, 'cleanup/part', ?, now())",
        cancelled,
        "a".repeat(64));
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());
    try (var worker = Executors.newSingleThreadExecutor();
        var holder = jdbcTemplate.getDataSource().getConnection()) {
      holder.setAutoCommit(false);
      try (var statement = holder.createStatement()) {
        statement.execute("SELECT 1 FROM import_upload WHERE id = " + busy + " FOR UPDATE");
        worker.submit(scheduler::purge).get(30, TimeUnit.SECONDS);
        assertThat(leftover()).isEmpty();
        assertThat(objectStorage.find("cleanup/part")).isEmpty();
      } finally {
        holder.rollback();
        holder.setAutoCommit(true);
      }
    }
    scheduler.purge();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM import_upload WHERE id = ?", String.class, busy))
        .isEqualTo("CANCELLED");
  }

  @Test
  void 조각_목록을_읽지_못하고_기다리면_정한_시간_뒤에_포기한다() throws Exception {
    long id = upload("CANCELLED", "1 hour");
    try (var worker = Executors.newSingleThreadExecutor();
        var holder = jdbcTemplate.getDataSource().getConnection()) {
      holder.setAutoCommit(false);
      try (var statement = holder.createStatement()) {
        statement.execute("LOCK TABLE import_upload_part IN ACCESS EXCLUSIVE MODE");
        var blocked = worker.submit(() -> splitter.deleteParts(id));
        assertThatThrownBy(() -> blocked.get(20, TimeUnit.SECONDS))
            .isInstanceOf(ExecutionException.class)
            .hasCauseInstanceOf(DataAccessException.class);
      } finally {
        holder.rollback();
        holder.setAutoCommit(true);
      }
    }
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

  @Test
  void 등록에서_밀린_조각을_지우지_못해도_기록이_남아_정리_작업이_지운다() {
    String key = "properties/1/uploads/1/00000000-0000-0000-0000-000000000001";
    var broken =
        new InMemoryObjectStorage() {
          @Override
          public void put(String stored, byte[] content, String contentType) {
            objectStorage.put(stored, content, contentType);
          }

          @Override
          public void delete(String stored) {
            throw new IllegalStateException("DELETE failed");
          }
        };

    new PendingFileCleaner(pendingFiles, broken)
        .storeUploadPart(1, key, new byte[] {1}, transaction, () -> false);

    assertThat(objectStorage.find(key)).isPresent();
    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();
    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM deletion_pending_object WHERE target_type = 'UPLOAD_PART'",
                Integer.class))
        .isZero();
  }
}
