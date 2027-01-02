package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository;
import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository.Row;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.SharedTaskVisibility;
import com.sairo.be.global.support.TaskKinds;
import com.sairo.be.global.support.TimeRules;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Slf4j
@Profile("!migrate")
@Service
public class ExportGenerationService {

  public static final String FAILURE_REASON = "내보내기 파일을 만들지 못했습니다.";
  public static final String REVOKED_REASON = "권한이 바뀌어 내보내기를 멈췄습니다.";
  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
  private static final int SWEEP_LIMIT = 50;
  private static final int FETCH_SIZE = 500;
  private static final int MAX_ATTEMPTS = 3;
  private static final Duration STALE = Duration.ofMinutes(5);
  private static final Duration BEAT = Duration.ofSeconds(5);
  private static final String TEMP_PREFIX = "sairo-export-";

  private static final class Abandoned extends RuntimeException {
    private Abandoned() {
      super(null, null, false, false);
    }
  }

  private final class Progress {
    private final long jobId;
    private final int token;
    private Instant last = clock.instant();

    private Progress(long jobId, int token) {
      this.jobId = jobId;
      this.token = token;
    }

    private void tick() {
      Instant now = clock.instant();
      if (Duration.between(last, now).compareTo(BEAT) < 0) {
        return;
      }
      last = now;
      if (!Boolean.TRUE.equals(writes.execute(status -> jobRepository.touch(jobId, token, now)))) {
        throw new Abandoned();
      }
    }
  }

  private record Attachment(String directory, long id, String objectKey) {}

  private final AdvisoryLock advisoryLock;
  private final ExportJobJdbcRepository jobRepository;
  private final JdbcClient jdbcClient;
  private final ObjectStorage objectStorage;
  private final ImportStoredFiles storedFiles;
  private final OfficeWriteRestriction writeRestriction;
  private final ExportScheduleNotices notices;
  private final TransactionTemplate writes;
  private final TransactionTemplate snapshot;
  private final Clock clock;
  private final boolean includeStandardBooks;
  private final ImportNewFields importFields;
  private final ImportRowNormalizer normalizer;
  private final TaskKinds taskKinds;

  public ExportGenerationService(
      ExportJobJdbcRepository jobRepository,
      AdvisoryLock advisoryLock,
      JdbcClient jdbcClient,
      ObjectStorage objectStorage,
      ImportStoredFiles storedFiles,
      OfficeWriteRestriction writeRestriction,
      ExportScheduleNotices notices,
      PlatformTransactionManager transactionManager,
      Clock clock,
      ImportNewFields importFields,
      ImportRowNormalizer normalizer,
      TaskKinds taskKinds,
      @Value("${sairo.export.standard-workbooks-enabled:false}") boolean includeStandardBooks) {
    this.includeStandardBooks = includeStandardBooks;
    this.importFields = importFields;
    this.normalizer = normalizer;
    this.taskKinds = taskKinds;
    this.advisoryLock = advisoryLock;
    this.jobRepository = jobRepository;
    this.jdbcClient = jdbcClient;
    this.objectStorage = objectStorage;
    this.storedFiles = storedFiles;
    this.writeRestriction = writeRestriction;
    this.notices = notices;
    this.writes = new TransactionTemplate(transactionManager);
    this.writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.snapshot = new TransactionTemplate(transactionManager);
    this.snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    this.snapshot.setReadOnly(true);
    this.clock = clock;
  }

  public void generate(long jobId) {
    Instant started = now();
    Optional<Integer> claimed =
        writes.execute(status -> jobRepository.claim(jobId, started, started.minus(STALE)));
    if (claimed == null || claimed.isEmpty()) {
      return;
    }
    int token = claimed.get();
    Row job = jobRepository.findById(jobId).orElseThrow();
    if (token > MAX_ATTEMPTS) {
      finishFailed(job, token, FAILURE_REASON, "FAILED");
      return;
    }
    try {
      generateClaimed(job, token);
    } catch (Abandoned abandoned) {
      log.info("취소되었거나 다른 작업이 이어받은 내보내기를 멈춥니다. exportId={}", jobId);
    } catch (RuntimeException e) {
      log.warn(
          "내보내기 파일 생성에 실패했습니다. exportId={} failureType={} sqlState={}",
          jobId,
          e.getClass().getSimpleName(),
          LogMasking.sqlState(e));
      finishFailed(job, token, FAILURE_REASON, "FAILED");
    }
  }

  public int generatePending() {
    for (int count = 0; count < SWEEP_LIMIT; count++) {
      List<Long> next = jobRepository.findPendingIds(now().minus(STALE), 1);
      if (next.isEmpty()) {
        return count;
      }
      generate(next.getFirst());
    }
    return SWEEP_LIMIT;
  }

  public int purgeExpired() {
    List<Row> expired = jobRepository.findExpiredWithFile(clock.instant(), SWEEP_LIMIT);
    int removed = 0;
    for (Row row : expired) {
      objectStorage.delete(row.fileObjectKey());
      Boolean cleared =
          writes.execute(
              status -> {
                if (!jobRepository.clearFile(row.id(), now())) {
                  return false;
                }
                jobRepository.recordEvent(row.officeId(), row.id(), null, "FILE_DELETED", now());
                return true;
              });
      if (Boolean.TRUE.equals(cleared)) {
        removed++;
      }
    }
    return removed;
  }

  private void generateClaimed(Row job, int token) {
    if ((job.recheckPermission() || job.scheduled()) && !now().isBefore(job.fileExpiresAt())) {
      finishFailed(job, token, FAILURE_REASON, "FAILED");
      return;
    }
    if (!stillAllowed(job)) {
      finishFailed(job, token, REVOKED_REASON, "PERMISSION_REVOKED");
      return;
    }
    Path file = null;
    try {
      file = Files.createTempFile(TEMP_PREFIX, ".zip");
      Path target = file;
      Progress progress = new Progress(job.id(), token);
      boolean everyTask =
          Boolean.TRUE.equals(snapshot.execute(status -> write(job, target, progress)));
      boolean partial = job.scope().equals("FULL") && !everyTask;
      if (partial || !stillAllowed(job, everyTask, false)) {
        finishFailed(job, token, REVOKED_REASON, "PERMISSION_REVOKED");
        return;
      }
      store(job, token, target, everyTask);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      deleteQuietly(file);
    }
  }

  private void store(Row job, int token, Path file, boolean everyTask) {
    String key = "exports/" + job.officeId() + "/" + job.id() + "-" + UUID.randomUUID() + ".zip";
    objectStorage.putFile(key, file, "application/zip");
    try (var stored = storedFiles.pending(key)) {
      writes.executeWithoutResult(
          status -> {
            stored.bind();
            if (!complete(job, token, key, everyTask)) {
              stored.discard();
            }
          });
    }
  }

  private boolean complete(Row job, int token, String key, boolean everyTask) {
    // 파일을 쓰는 동안 소속이나 허용 표가 바뀔 수 있다. 잠금은 최종 확정 때만 잡는다.
    if (!stillAllowed(job, everyTask, true)) {
      failInTransaction(job, token, REVOKED_REASON, "PERMISSION_REVOKED");
      return false;
    }
    Instant completedAt = now();
    if ((job.recheckPermission() || job.scheduled())
        && !completedAt.isBefore(job.fileExpiresAt())) {
      failInTransaction(job, token, FAILURE_REASON, "FAILED");
      return false;
    }
    if (!jobRepository.complete(job.id(), token, key, completedAt)) {
      return false;
    }
    jobRepository.recordEvent(job.officeId(), job.id(), null, "COMPLETED", now());
    if (job.scheduled()) {
      notices.ready(job);
    }
    return true;
  }

  private void finishFailed(Row job, int token, String reason, String action) {
    writes.executeWithoutResult(status -> failInTransaction(job, token, reason, action));
  }

  private void failInTransaction(Row job, int token, String reason, String action) {
    if (jobRepository.failPending(job.id(), token, reason, now())) {
      jobRepository.recordEvent(job.officeId(), job.id(), null, action, now());
      if (job.scheduled()) {
        notices.failed(job);
      }
    }
  }

  private boolean stillAllowed(Row job) {
    return stillAllowed(job, false, false);
  }

  private boolean stillAllowed(Row job, boolean everyTask, boolean lock) {
    if (!job.recheckPermission() && !job.scheduled()) {
      return !job.scope().equals("FULL") || wholeOffice(job, lock);
    }
    Optional<String> role =
        jobRepository.activeRole(job.officeId(), job.createdByMembershipId(), lock);
    if (role.isEmpty()) {
      return false;
    }
    if (job.scheduled()) {
      return role.get().equals("OWNER")
          && jobRepository.activeSchedule(job.officeId(), job.createdByMembershipId(), lock)
          && !writeRestriction.businessDataWriteBlocked(job.officeId());
    }
    if (role.get().equals("OWNER")) {
      return true;
    }
    if (everyTask) {
      return false;
    }
    if (lock) {
      advisoryLock.lockSharedForTransaction("export-policy:" + job.officeId());
    }
    return role.get().equals("AGENT")
        && job.scope().equals("TABLES")
        && jobRepository.findAllowedTables(job.officeId()).containsAll(job.tableCodes());
  }

  private static void deleteQuietly(Path file) {
    if (file == null) {
      return;
    }
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      log.warn("내보내기 임시 파일을 지우지 못했습니다. failureType={}", e.getClass().getSimpleName());
    }
  }

  private static final String RETAINED_DOCUMENT_CONDITION =
      " AND (t.retention_end_date IS NULL OR t.retention_end_date >= CURRENT_DATE)"
          + " AND EXISTS (SELECT 1 FROM legal_retention_rule r WHERE r.rule_code ="
          + " CASE t.document_type WHEN 'SALES_CONTRACT' THEN 'OFFICE_CONTRACT_DOCUMENT'"
          + " ELSE 'OFFICE_EXPLANATION_DOCUMENT' END)";

  static final List<ExportTables.Source> ARCHIVE_SOURCES =
      List.of(
          ExportTables.sourceOf("contract"),
          ExportTables.sourceOf("contract_document").where(RETAINED_DOCUMENT_CONDITION),
          ExportTables.sourceOf("contract_fee"),
          ExportTables.sourceOf("contract_fee_transaction"),
          ExportTables.sourceOf("contract_payment_schedule"),
          ExportTables.sourceOf("contract_payment_transaction"));

  private void writeArchive(Row job, Path file, Progress progress) {
    Map<String, Long> rowCounts = new LinkedHashMap<>();
    try (ZipOutputStream zip = open(file)) {
      for (ExportTables.Source source : ARCHIVE_SOURCES) {
        zip.putNextEntry(new ZipEntry("data/" + source.fileName()));
        rowCounts.put(
            "data/" + source.fileName(),
            writeCsvQuery(zip, source.sql(false, false), job, progress));
        zip.closeEntry();
      }
      AttachmentReport filesReport = writeAttachments(zip, job.officeId(), progress, false);
      ObjectNode manifest = MAPPER.createObjectNode();
      manifest.put("exportId", job.id());
      manifest.put("scope", job.scope());
      manifest.put("archiveGrantId", job.archiveGrantId());
      manifest.put("generatedAt", clock.instant().toString());
      manifest.put("encoding", "UTF-8 (BOM)");
      ObjectNode files = manifest.putObject("rowCounts");
      rowCounts.forEach(files::put);
      manifest
          .putObject("attachmentSummary")
          .put("included", filesReport.included())
          .put("missing", filesReport.missing());
      manifest.set("attachments", filesReport.entries());
      zip.putNextEntry(new ZipEntry("manifest.json"));
      zip.write(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
      zip.closeEntry();
    } catch (IOException e) {
      throw new IllegalStateException("내보내기 압축 파일을 만들 수 없습니다.", e);
    }
  }

  private static ZipOutputStream open(Path file) throws IOException {
    return new ZipOutputStream(
        new BufferedOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8);
  }

  private boolean write(Row job, Path file, Progress progress) {
    if (job.scope().equals("ARCHIVE")) {
      writeArchive(job, file, progress);
      return false;
    }
    boolean full = job.scope().equals("FULL");
    List<ExportTables> tables =
        full
            ? List.of(ExportTables.values())
            : job.tableCodes().stream().map(ExportTables::valueOf).toList();
    boolean everyTask = wholeOffice(job, false);
    Long taskViewer = everyTask ? null : job.createdByMembershipId();
    Map<String, Long> rowCounts = new LinkedHashMap<>();
    List<ExportTables.Source> used = new ArrayList<>();
    try (ZipOutputStream zip = open(file)) {
      for (ExportTables table : tables) {
        for (ExportTables.Source source : table.sources()) {
          String sql = visibleTo(taskViewer, source).sql(job.from() != null, job.to() != null);
          if (source.skippedWhenEmpty() && !hasRows(sql, job)) {
            continue;
          }
          zip.putNextEntry(new ZipEntry("data/" + source.fileName()));
          rowCounts.put("data/" + source.fileName(), writeCsvQuery(zip, sql, job, progress));
          zip.closeEntry();
          used.add(source);
        }
      }
      if (full) {
        writeFullExtras(zip, job, tables, used, rowCounts, progress);
      }
    } catch (IOException e) {
      throw new IllegalStateException("내보내기 압축 파일을 만들 수 없습니다.", e);
    }
    return everyTask && tables.contains(ExportTables.TASK);
  }

  private boolean hasRows(String sql, Row job) {
    return Boolean.TRUE.equals(
        exportQuery("SELECT EXISTS (" + sql + ")", job).query(Boolean.class).single());
  }

  private boolean wholeOffice(Row job, boolean lock) {
    boolean owner =
        jobRepository
            .activeRole(job.officeId(), job.createdByMembershipId(), lock)
            .filter("OWNER"::equals)
            .isPresent();
    return owner || returnExport(job) && returnGranted(job, lock);
  }

  private static boolean returnExport(Row job) {
    return job.scope().equals("FULL") && !job.recheckPermission() && !job.scheduled();
  }

  private boolean returnGranted(Row job, boolean lock) {
    return jobRepository
        .returnGrantExpiry(job.officeId(), job.createdByMembershipId(), lock)
        .filter(expiresAt -> clock.instant().isBefore(expiresAt))
        .isPresent();
  }

  private static ExportTables.Source visibleTo(Long taskViewer, ExportTables.Source source) {
    return source.table().equals("task")
        ? source.where(SharedTaskVisibility.condition(taskViewer))
        : source;
  }

  private void writeFullExtras(
      ZipOutputStream zip,
      Row job,
      List<ExportTables> tables,
      List<ExportTables.Source> used,
      Map<String, Long> rowCounts,
      Progress progress)
      throws IOException {
    String tableNames =
        used.stream().map(source -> "'" + source.table() + "'").collect(Collectors.joining(","));
    String columnNames =
        used.stream()
            .flatMap(
                source ->
                    source.columns().stream()
                        .map(column -> "('" + source.table() + "','" + column + "')"))
            .collect(Collectors.joining(","));
    zip.putNextEntry(new ZipEntry("field_dictionary.csv"));
    rowCounts.put(
        "field_dictionary.csv",
        writeCsvQuery(
            zip,
            "SELECT c.relname AS table_name, a.attname AS column_name,"
                + " format_type(a.atttypid, a.atttypmod) AS data_type,"
                + " col_description(a.attrelid, a.attnum) AS description"
                + " FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid"
                + " WHERE c.relnamespace = current_schema()::regnamespace AND a.attnum > 0"
                + " AND NOT a.attisdropped AND (c.relname, a.attname) IN ("
                + columnNames
                + ") ORDER BY c.relname, a.attnum",
            null,
            progress));
    zip.closeEntry();
    zip.putNextEntry(new ZipEntry("relations.csv"));
    rowCounts.put(
        "relations.csv",
        writeCsvQuery(
            zip,
            "SELECT cl.relname AS child_table, att.attname AS child_column,"
                + " rcl.relname AS parent_table, ratt.attname AS parent_column"
                + " FROM pg_constraint con JOIN pg_class cl ON cl.oid = con.conrelid"
                + " JOIN pg_class rcl ON rcl.oid = con.confrelid"
                + " CROSS JOIN LATERAL unnest(con.conkey, con.confkey) AS k(a, ra)"
                + " JOIN pg_attribute att ON att.attrelid = con.conrelid AND att.attnum = k.a"
                + " JOIN pg_attribute ratt ON ratt.attrelid = con.confrelid AND ratt.attnum = k.ra"
                + " WHERE con.contype = 'f' AND cl.relnamespace = current_schema()::regnamespace"
                + " AND (cl.relname, att.attname) IN ("
                + columnNames
                + ") AND rcl.relname IN ("
                + tableNames
                + ") ORDER BY cl.relname, att.attname",
            null,
            progress));
    zip.closeEntry();
    AttachmentReport filesReport = writeAttachments(zip, job.officeId(), progress, true);
    ObjectNode manifest = MAPPER.createObjectNode();
    manifest.put("exportId", job.id());
    manifest.put("scope", job.scope());
    manifest.put("generatedAt", clock.instant().toString());
    manifest.put("encoding", "UTF-8 (BOM)");
    if (includeStandardBooks) {
      var stats = writeStandardBooks(zip, job, rowCounts, progress);
      var report = manifest.putObject("standardWorkbooks");
      report.put("scope", "고객 7열·매물 16열만 반입합니다. 각 유형에 해당하는 시트를 선택하고 같은 사무소의 자료에는 같은 출처 이름을 사용하세요.");
      report.put(
          "limitations",
          "반환 CSV와 첨부는 별도입니다. reimport 폴더는 관계·거래 금액·상태·담당자·첨부를 포함하지 않습니다. 원본 번호는 이 사무소에서 사용한"
              + " 번호입니다.");
      report.put("formats", "번호와 연락처는 텍스트, 면적은 ㎡, 관리비는 원, 날짜는 연-월-일, 참과 거짓은 예와 아니오입니다.");
      var details = report.putObject("counts");
      stats.forEach(details::put);
      if (importFields.allows(ImportTargetType.CONTRACT)) {
        writeExtendedBooks(zip, job, rowCounts, progress, manifest.putObject("workbooksV2"));
      }
    }
    ArrayNode tableNodes = manifest.putArray("tables");
    tables.forEach(table -> tableNodes.add(table.name()));
    ObjectNode files = manifest.putObject("rowCounts");
    rowCounts.forEach(files::put);
    manifest
        .putObject("attachmentSummary")
        .put("included", filesReport.included())
        .put("missing", filesReport.missing());
    manifest.set("attachments", filesReport.entries());
    zip.putNextEntry(new ZipEntry("manifest.json"));
    zip.write(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
    zip.closeEntry();
  }

  private record AttachmentReport(ArrayNode entries, long included, long missing) {}

  private AttachmentReport writeAttachments(
      ZipOutputStream zip, long officeId, Progress progress, boolean full) throws IOException {
    ArrayNode entries = MAPPER.createArrayNode();
    long included = 0;
    byte[] buffer = new byte[64 * 1024];
    for (String type :
        full ? List.of("property_photo", "contract_document") : List.of("contract_document")) {
      long after = 0;
      while (true) {
        List<Attachment> page = attachmentPage(officeId, type, full, after);
        if (page.isEmpty()) {
          break;
        }
        for (Attachment attachment : page) {
          progress.tick();
          String path = attachmentPath(attachment);
          boolean present =
              objectStorage.readContent(
                  attachment.objectKey(),
                  (input, length) -> {
                    zip.putNextEntry(new ZipEntry(path));
                    ExportAttachment.copy(input, length, zip, buffer, progress::tick);
                    zip.closeEntry();
                  });
          entries.addObject().put("path", path).put("included", present);
          if (present) {
            included++;
          }
          after = attachment.id();
        }
      }
    }
    return new AttachmentReport(entries, included, entries.size() - included);
  }

  private List<Attachment> attachmentPage(long officeId, String type, boolean full, long after) {
    String sql =
        type.equals("property_photo")
            ? "SELECT t.id, t.object_key FROM property_photo t JOIN property p ON p.id ="
                + " t.property_id WHERE p.office_id = :officeId"
            : "SELECT t.id, t.object_key FROM contract_document t JOIN contract c ON c.id ="
                + " t.contract_id WHERE c.office_id = :officeId"
                + (full ? "" : RETAINED_DOCUMENT_CONDITION);
    return jdbcClient
        .sql(sql + " AND t.id > :after ORDER BY t.id LIMIT 128")
        .param("officeId", officeId)
        .param("after", after)
        .query((rs, n) -> new Attachment(type, rs.getLong(1), rs.getString(2)))
        .list();
  }

  private static String attachmentPath(Attachment attachment) {
    String key = attachment.objectKey();
    int dot = key.lastIndexOf('.');
    String extension =
        dot >= 0 && key.length() - dot <= 6 ? key.substring(dot).toLowerCase(Locale.ROOT) : "";
    return "attachments/" + attachment.directory() + "/" + attachment.id() + extension;
  }

  private JdbcClient.StatementSpec exportQuery(String sql, Row job) {
    var statement = jdbcClient.sql(sql).withFetchSize(FETCH_SIZE);
    if (job != null) {
      statement =
          statement
              .param("officeId", job.officeId())
              .param("taskViewer", job.createdByMembershipId());
      if (job.from() != null) {
        statement =
            statement.param("from", Timestamp.from(TimeRules.startOfDisplayDay(job.from())));
      }
      if (job.to() != null) {
        statement =
            statement.param("until", Timestamp.from(TimeRules.endOfDisplayDayExclusive(job.to())));
      }
    }
    return statement;
  }

  private Map<String, Long> writeStandardBooks(
      ZipOutputStream zip, Row job, Map<String, Long> counts, Progress progress)
      throws IOException {
    // FULL을 만들 때 사용한 동일한 반복 읽기 스냅샷·사무소·기간을 적용한다.
    try (var books = new StandardReimportBooks(zip, counts)) {
      for (var kind : StandardReimportBooks.Kind.values()) {
        var source = ExportTables.sourceOf(kind.table);
        if (!source.columns().containsAll(kind.columns)) {
          throw new IllegalStateException("표준 양식 열이 내보내기 범위를 벗어났습니다.");
        }
        String sql = source.sql(job.from() != null, job.to() != null);
        Long read =
            exportQuery(sql, job)
                .query(
                    (ResultSetExtractor<Long>)
                        result -> {
                          long seen = 0;
                          while (result.next()) {
                            if (seen++ % FETCH_SIZE == 0) progress.tick();
                            try {
                              books.accept(kind, result);
                            } catch (IOException e) {
                              throw new java.io.UncheckedIOException(e);
                            }
                          }
                          return seen;
                        });
        if (read == null || !read.equals(counts.get("data/" + source.fileName()))) {
          throw new IllegalStateException("반환 행 수와 표준 양식 조회 행 수가 일치하지 않습니다.");
        }
      }
      return books.finish();
    }
  }

  private void writeExtendedBooks(
      ZipOutputStream zip,
      Row job,
      Map<String, Long> counts,
      Progress progress,
      ObjectNode manifest)
      throws IOException {
    manifest.put(
        "order",
        "동일한 출처 이름으로 reimport의 고객, reimport-v2의 매물, 계약 순으로 모든 분권을 가져오세요. 기존 16열 매물을 먼저 가져오면 같은 번호의"
            + " 확장 매물은 중복으로 처리됩니다.");
    manifest.put(
        "property",
        "건물명과 거래 가능 조건 1건을 반입합니다. 금액은 원이며 만원 표기 입력은 원으로 환산합니다. 0과 빈칸을 구분합니다. 같은 사무소에서 원본 매물의 담당자와"
            + " 이름, 담당 가능 여부를 대조합니다. 원본 담당자를 확인할 수 없으면 반입할 사무소의 담당자를 직접 지정해야 합니다. 이름만으로 연결하지"
            + " 않습니다.");
    manifest.put(
        "contract",
        "서명 또는 종료된 계약의 체결일, 임대 기간과 만기, 실제 종료일, 양쪽 당사자 각 1인과 매물·고객 번호를 반입합니다. 정산·첨부와 담당자 배정 이력은 복원하지"
            + " 않습니다. 계약 당사자는 같은 출처의 원본 고객 번호로만 연결합니다. 번호가 없으면 미연결로 표시하고 번호가 있는데 찾지 못하면 해당 행을"
            + " 중단합니다.");
    manifest.put(
        "references",
        "reference-v2는 대조용입니다. 원본 출처·번호와 회수번호, 소유주·점유자의 고객번호·연락처와 기간을 확인하세요. 점유자가 현세입자인지는 별도로"
            + " 확인하세요. 일반 반입은 소유·점유 관계를 만들지 않습니다. 고객과 매물을 가져온 뒤 각 관계를 별도로 확인하고 등록해 주세요.");
    manifest.put(
        "countsMeaning",
        "read는 written, excluded, unsupported, failed의 합입니다. normalized는 반입 전 값 변환이나 경고가 있는 written"
            + " 행입니다. notWritten은 양식에서 빠진 행, referenceOnly는 대조표 전용 행, notForReimport는 두 수의 합입니다. 실제"
            + " 저장·실패·중복 건수는 반입 결과에서 확인하세요. 미지원 내역은 원본 CSV를 확인하세요.");
    var details = manifest.putObject("counts");
    for (var kind : ReimportSheets.values()) {
      try (var workbook = new ReimportWorkbook(kind, zip, counts, normalizer)) {
        var query = exportQuery(kind.sql(job.from() != null, job.to() != null), job);
        Long read =
            query.query(
                (ResultSetExtractor<Long>)
                    result -> {
                      long seen = 0;
                      while (result.next()) {
                        if (seen++ % FETCH_SIZE == 0) progress.tick();
                        try {
                          workbook.accept(result);
                        } catch (IOException e) {
                          throw new UncheckedIOException(e);
                        }
                      }
                      return seen;
                    });
        var stats = workbook.finish();
        if (!stats.get("read").equals(read)) {
          throw new IllegalStateException("확장 양식의 처리 행 수가 조회 결과와 일치하지 않습니다.");
        }
        String table =
            switch (kind) {
              case PROPERTY -> "property";
              case CONTRACT -> "contract";
              case CONTACTS -> "property_owner_occupant";
              case SOURCE_IDS -> null;
            };
        if (table != null && !stats.get("read").equals(counts.get("data/" + table + ".csv"))) {
          throw new IllegalStateException("반환 행 수와 확장 양식 조회 행 수가 일치하지 않습니다.");
        }
        stats.forEach(details.putObject(kind.name())::put);
        if (kind == ReimportSheets.CONTACTS) {
          var restore = manifest.putObject("relationRestore");
          restore.put("version", 1);
          restore.put("mode", "SEPARATE_CONFIRMATION_REQUIRED");
          restore.put("automatic", false);
          restore.put("previewPath", "/api/import-relations/preview");
          restore.put("confirmPath", "/api/import-relations/confirm");
          restore.put("requiresOwner", true);
          restore.put(
              "confirmation",
              "대상 사무소에서 별도 복원이 활성화된 경우에만 대표가 한 건씩 확인할 수 있습니다. 같은 출처의 활성 매물과 고객을 미리 보고 미리보기 번호와 고객"
                  + " 버전, 명시 확인을 보냅니다. 원본 관계번호의 재사용 검사는 같은 대표의 24시간 이내 요청에 적용되며 이미 존재하는 관계와 기간은 계속"
                  + " 대조합니다.");
          restore.put("referenceFiles", "reference-v2/contacts-*.xlsx");
          restore.put("sourceRows", stats.get("read"));
          restore.put("ownerRows", stats.getOrDefault("reference.OWNER", 0L));
          restore.put("occupantRows", stats.getOrDefault("reference.OCCUPANT", 0L));
          restore.put("manualReviewRows", stats.get("referenceOnly"));
          restore.put("unavailableRows", stats.get("notWritten"));
          restore.put("notRestoredByImport", stats.get("notForReimport"));
          restore
              .putArray("requiredColumns")
              .add("관계번호")
              .add("매물번호")
              .add("고객번호")
              .add("역할")
              .add("시작일");
          restore.put(
              "instructions",
              "같은 출처에서 가져온 매물·고객 번호를 대상 사무소 안에서 확인하세요. 관계번호로 중복을 대조하고 역할과 시작일, 종료일을 확인한 뒤 권한 있는"
                  + " 담당자가 별도 등록합니다. 점유자를 임차인으로 추정하거나 이름·연락처로 연결하지 마세요. 자동 복원과 원본 확인자 이력 이전은 지원하지"
                  + " 않습니다.");
        }
      }
    }
  }

  private long writeCsvQuery(ZipOutputStream zip, String sql, Row job, Progress progress)
      throws IOException {
    OutputStreamWriter writer = new OutputStreamWriter(zip, StandardCharsets.UTF_8);
    zip.write(BOM);
    CSVFormat format = CSVFormat.DEFAULT.builder().setRecordSeparator("\r\n").get();
    CSVPrinter printer = new CSVPrinter(writer, format);
    var statement = exportQuery(sql, job);
    try {
      Long count =
          statement.query(
              (ResultSetExtractor<Long>)
                  rs -> {
                    ResultSetMetaData meta = rs.getMetaData();
                    int columns = meta.getColumnCount();
                    List<String> header = new ArrayList<>();
                    for (int i = 1; i <= columns; i++) {
                      header.add(meta.getColumnLabel(i));
                    }
                    long rows = 0;
                    try {
                      printer.printRecord(header);
                      while (rs.next()) {
                        List<Object> values = new ArrayList<>(columns);
                        for (int i = 1; i <= columns; i++) {
                          values.add(cell(shown(header.get(i - 1), rs.getObject(i))));
                        }
                        printer.printRecord(values);
                        rows++;
                        if (rows % FETCH_SIZE == 0) {
                          progress.tick();
                        }
                      }
                    } catch (IOException e) {
                      throw new IllegalStateException(e);
                    }
                    return rows;
                  });
      printer.flush();
      return count == null ? 0 : count;
    } catch (IllegalStateException e) {
      if (e.getCause() instanceof IOException io) {
        throw io;
      }
      throw e;
    }
  }

  private Object shown(String column, Object value) {
    return column.equals("task_kind") ? taskKinds.shown((String) value) : value;
  }

  /** 수식으로 해석될 수 있는 문자열 셀은 작은따옴표를 앞에 붙이고, 숫자와 불리언은 그대로 둔다. */
  static Object cell(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Number || value instanceof Boolean) {
      return value;
    }
    String text = value.toString();
    return startsLikeFormula(text) ? "'" + text : text;
  }

  private static final String FORMULA_CHARS = "=+-@\uFF1D\uFF0B\uFF0D\uFF20";

  /** 첫 글자가 탭·CR이거나, 앞 공백을 건너뛴 첫 글자가 반각·전각 수식 문자이면 참이다. */
  static boolean startsLikeFormula(String text) {
    if (text.isEmpty()) {
      return false;
    }
    char first = text.charAt(0);
    if (first == '\t' || first == '\r') {
      return true;
    }
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (Character.isWhitespace(ch) || Character.isSpaceChar(ch)) {
        continue;
      }
      return FORMULA_CHARS.indexOf(ch) >= 0;
    }
    return false;
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
