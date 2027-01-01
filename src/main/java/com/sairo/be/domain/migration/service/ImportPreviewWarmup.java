package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 1)
@ConditionalOnProperty(name = "sairo.warmup.enabled", havingValue = "true", matchIfMissing = true)
public class ImportPreviewWarmup implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(ImportPreviewWarmup.class);
  static final int ROWS = 2_000;
  static final Duration STOP_GRACE = Duration.ofSeconds(1);
  private static final int OUT_OF_TIME = -1;
  private static final long ABSENT_ID = -1L;
  private static final String SHEET_NAME = "Sheet1";
  private static final String SOURCE_SYSTEM = "WARMUP";
  private static final String EXTRA_COLUMN = "희망 지역";

  record Result(int rounds, int newRows) {}

  private record WarmupSheet(
      ImportTargetType type, Map<String, String> columnByField, boolean extras, byte[] csv) {}

  private final ApplicationContext context;
  private final ImportRowNormalizer normalizer;
  private final ImportDuplicateClassifier classifier;
  private final PlatformTransactionManager transactionManager;
  private final String runtimeMode;
  private final Duration budget;
  private volatile Result lastResult;

  public ImportPreviewWarmup(
      ApplicationContext context,
      ImportRowNormalizer normalizer,
      ImportDuplicateClassifier classifier,
      PlatformTransactionManager transactionManager,
      @Value("${sairo.db.runtime-mode:LEGACY}") String runtimeMode,
      @Value("${sairo.warmup.import-budget:PT7S}") Duration budget) {
    this.context = context;
    this.normalizer = normalizer;
    this.classifier = classifier;
    this.transactionManager = transactionManager;
    this.runtimeMode = runtimeMode;
    this.budget = budget;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (budget.isZero()
        || "OPERATOR".equalsIgnoreCase(runtimeMode.strip())
        || !(context instanceof WebServerApplicationContext web)
        || web.getWebServer() == null) {
      return;
    }
    long started = System.nanoTime();
    long end = started + budget.toNanos();
    long deadline = end - Math.min(STOP_GRACE.toNanos(), budget.toNanos() / 4);
    ExecutorService worker =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("import-preview-warmup").factory());
    Future<Result> warming = worker.submit(() -> warm(deadline, Integer.MAX_VALUE));
    try {
      Result result = warming.get(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS);
      lastResult = result;
      log.info(
          "가져오기 미리보기 예열 완료: {}바퀴, {}ms",
          result.rounds(),
          Duration.ofNanos(System.nanoTime() - started).toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("가져오기 미리보기 예열이 중단됐습니다.");
    } catch (TimeoutException e) {
      log.warn("가져오기 미리보기 예열이 정한 시간을 넘겨 기다리지 않고 기동을 이어 갑니다.");
    } catch (ExecutionException e) {
      log.warn("가져오기 미리보기 예열을 마치지 못했습니다. 원인={}", e.getCause().getClass().getSimpleName());
    } finally {
      worker.shutdownNow();
    }
  }

  Result lastResult() {
    return lastResult;
  }

  Result warm(long deadline, int maxRounds) {
    List<WarmupSheet> sheets = List.of(plainCustomers(), detailedCustomers(), properties());
    int rounds = 0;
    int newRows = 0;
    while (rounds < maxRounds && remaining(deadline) > 0) {
      int fresh = preview(sheets.get(rounds % sheets.size()), deadline);
      if (fresh == OUT_OF_TIME) {
        break;
      }
      newRows += fresh;
      rounds++;
    }
    return new Result(rounds, newRows);
  }

  private static long remaining(long deadline) {
    return Thread.currentThread().isInterrupted() ? 0 : deadline - System.nanoTime();
  }

  private int preview(WarmupSheet source, long deadline) {
    ParsedSheet sheet =
        SpreadsheetParser.parse(source.csv(), "warmup.csv", SHEET_NAME)
            .find(SHEET_NAME)
            .orElseThrow();
    var headers = new ImportSensitiveColumns.PreviewHeaders();
    List<NormalizedRow> rows = new ArrayList<>(sheet.rows().size());
    for (ParsedRow row : sheet.rows()) {
      if (remaining(deadline) <= 0) {
        return OUT_OF_TIME;
      }
      Map<String, String> raw = new LinkedHashMap<>();
      int cell = 0;
      for (String field : source.columnByField().keySet()) {
        raw.put(field, row.cell(cell++));
      }
      rows.add(
          normalizer.normalize(
              source.type(),
              raw,
              source.columnByField(),
              ImportTargetFields.autoSourceId(ABSENT_ID, row.rowNumber()),
              extras(source, row, cell),
              headers));
    }
    long left = remaining(deadline);
    if (left <= 0) {
      return OUT_OF_TIME;
    }
    ImportDuplicateClassifier.Session session = open(source.type(), rows, left);
    int newRows = 0;
    for (NormalizedRow row : rows) {
      if (!row.hasError() && !session.judge(row).skipped()) {
        session.markCreated(row);
        newRows++;
      }
    }
    return newRows;
  }

  private ImportDuplicateClassifier.Session open(
      ImportTargetType type, List<NormalizedRow> rows, long left) {
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
    transaction.setReadOnly(true);
    transaction.setTimeout((int) TimeUnit.NANOSECONDS.toSeconds(left) + 1);
    return transaction.execute(status -> classifier.open(ABSENT_ID, type, SOURCE_SYSTEM, rows));
  }

  private static List<ImportExtraValue> extras(WarmupSheet source, ParsedRow row, int cell) {
    String value = source.extras() ? row.cell(cell) : null;
    return value == null || value.isBlank()
        ? List.of()
        : List.of(new ImportExtraValue(EXTRA_COLUMN, value));
  }

  private static WarmupSheet plainCustomers() {
    Map<String, String> columns = new LinkedHashMap<>();
    columns.put(ImportTargetFields.CUSTOMER_NAME, "고객명");
    columns.put(ImportTargetFields.CUSTOMER_PHONE, "전화번호");
    columns.put(ImportTargetFields.CUSTOMER_EMAIL, "이메일");
    columns.put(ImportTargetFields.CUSTOMER_MEMO, "메모");
    return sheet(
        ImportTargetType.CUSTOMER,
        columns,
        false,
        i ->
            "예열고객%d,010-0000-%04d,%s,%s"
                .formatted(
                    i,
                    i,
                    i % 3 == 0 ? "" : "warmup" + i + "@example.invalid",
                    i % 4 == 0 ? "" : "예열용 가상 상담 내용 " + i));
  }

  private static WarmupSheet detailedCustomers() {
    Map<String, String> columns = new LinkedHashMap<>();
    columns.put(ImportTargetFields.CUSTOMER_SOURCE_ID, "번호");
    columns.put(ImportTargetFields.CUSTOMER_NAME, "성명");
    columns.put(ImportTargetFields.CUSTOMER_PHONE, "휴대폰");
    columns.put(ImportTargetFields.CUSTOMER_SECONDARY_PHONE, "집전화");
    columns.put(ImportTargetFields.CUSTOMER_MEMO, "비고");
    return sheet(
        ImportTargetType.CUSTOMER,
        columns,
        true,
        i ->
            "W-%d,Warmup 고객 %d,0100000%04d,%s,%s,%s"
                .formatted(
                    i,
                    i,
                    i,
                    i % 2 == 0 ? "" : "02-000-%04d".formatted(i),
                    i % 5 == 0 ? "\"보증금 3,000, 월세 %d\"".formatted(50 + i % 50) : "",
                    i % 3 == 0 ? "" : "가상동 " + i % 40));
  }

  private static WarmupSheet properties() {
    Map<String, String> columns = new LinkedHashMap<>();
    columns.put(ImportTargetFields.PROPERTY_SOURCE_ID, "매물번호");
    columns.put(ImportTargetFields.PROPERTY_NAME, "매물명");
    columns.put(ImportTargetFields.PROPERTY_ADDRESS, "주소");
    columns.put(ImportTargetFields.PROPERTY_ADDRESS_DETAIL, "상세주소");
    columns.put(ImportTargetFields.EXCLUSIVE_AREA, "전용면적(평)");
    return sheet(
        ImportTargetType.PROPERTY,
        columns,
        false,
        i ->
            "W-%d,예열매물 %d,가상시 가상구 예열로 %d,%s,%s"
                .formatted(
                    i,
                    i,
                    i + 1,
                    i % 3 == 0 ? "" : i % 20 + 1 + "0" + (i % 6 + 1) + "호",
                    i % 4 == 0 ? "" : 20 + i % 40));
  }

  private static WarmupSheet sheet(
      ImportTargetType type, Map<String, String> columns, boolean extras, IntFunction<String> row) {
    StringBuilder csv = new StringBuilder(ROWS * 80);
    csv.append(String.join(",", columns.values()));
    if (extras) {
      csv.append(',').append(EXTRA_COLUMN);
    }
    csv.append('\n');
    for (int i = 0; i < ROWS; i++) {
      csv.append(row.apply(i)).append('\n');
    }
    return new WarmupSheet(type, columns, extras, csv.toString().getBytes(StandardCharsets.UTF_8));
  }
}
