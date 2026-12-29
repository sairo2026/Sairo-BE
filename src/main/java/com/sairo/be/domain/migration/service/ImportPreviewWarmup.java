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

@Profile("!migrate")
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 1)
@ConditionalOnProperty(name = "sairo.warmup.enabled", havingValue = "true", matchIfMissing = true)
public class ImportPreviewWarmup implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(ImportPreviewWarmup.class);
  static final int ROWS = 2_000;
  private static final long ABSENT_ID = -1L;
  private static final String SHEET_NAME = "Sheet1";
  private static final String SOURCE_SYSTEM = "WARMUP";
  private static final Map<String, String> COLUMN_BY_FIELD = columns();

  record Result(int rounds, int newRows) {}

  private final ApplicationContext context;
  private final ImportRowNormalizer normalizer;
  private final ImportDuplicateClassifier classifier;
  private final String runtimeMode;
  private final Duration budget;

  public ImportPreviewWarmup(
      ApplicationContext context,
      ImportRowNormalizer normalizer,
      ImportDuplicateClassifier classifier,
      @Value("${sairo.db.runtime-mode:LEGACY}") String runtimeMode,
      @Value("${sairo.warmup.import-budget:PT3S}") Duration budget) {
    this.context = context;
    this.normalizer = normalizer;
    this.classifier = classifier;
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
    try {
      Result result = warm();
      log.info(
          "가져오기 미리보기 예열 완료: {}바퀴, {}ms",
          result.rounds(),
          Duration.ofNanos(System.nanoTime() - started).toMillis());
    } catch (RuntimeException e) {
      log.warn("가져오기 미리보기 예열을 마치지 못했습니다. 원인={}", e.getClass().getSimpleName());
    }
  }

  Result warm() {
    byte[] csv = syntheticCsv();
    long deadline = System.nanoTime() + budget.toNanos();
    int rounds = 0;
    int newRows = 0;
    do {
      newRows += preview(csv);
      rounds++;
    } while (System.nanoTime() < deadline);
    return new Result(rounds, newRows);
  }

  private int preview(byte[] csv) {
    ParsedSheet sheet =
        SpreadsheetParser.parse(csv, "warmup.csv", SHEET_NAME).find(SHEET_NAME).orElseThrow();
    var headers = new ImportSensitiveColumns.PreviewHeaders();
    List<NormalizedRow> rows = new ArrayList<>(sheet.rows().size());
    for (ParsedRow row : sheet.rows()) {
      Map<String, String> raw = new LinkedHashMap<>();
      int cell = 0;
      for (String field : COLUMN_BY_FIELD.keySet()) {
        raw.put(field, row.cell(cell++));
      }
      rows.add(
          normalizer.normalize(
              ImportTargetType.CUSTOMER,
              raw,
              COLUMN_BY_FIELD,
              ImportTargetFields.autoSourceId(ABSENT_ID, row.rowNumber()),
              List.of(),
              headers));
    }
    ImportDuplicateClassifier.Session session =
        classifier.open(ABSENT_ID, ImportTargetType.CUSTOMER, SOURCE_SYSTEM, rows);
    int newRows = 0;
    for (NormalizedRow row : rows) {
      if (!row.hasError() && !session.judge(row).skipped()) {
        session.markCreated(row);
        newRows++;
      }
    }
    return newRows;
  }

  private static Map<String, String> columns() {
    Map<String, String> columns = new LinkedHashMap<>();
    columns.put(ImportTargetFields.CUSTOMER_NAME, "고객명");
    columns.put(ImportTargetFields.CUSTOMER_PHONE, "전화번호");
    columns.put(ImportTargetFields.CUSTOMER_EMAIL, "이메일");
    columns.put(ImportTargetFields.CUSTOMER_MEMO, "메모");
    return columns;
  }

  private static byte[] syntheticCsv() {
    StringBuilder csv = new StringBuilder(ROWS * 80);
    csv.append(String.join(",", COLUMN_BY_FIELD.values())).append('\n');
    for (int i = 0; i < ROWS; i++) {
      csv.append("예열고객").append(i);
      csv.append(",010-0000-").append(String.valueOf(10_000 + i), 1, 5);
      csv.append(",warmup").append(i).append("@example.invalid");
      csv.append(",예열용 가상 상담 내용 ").append(i).append('\n');
    }
    return csv.toString().getBytes(StandardCharsets.UTF_8);
  }
}
