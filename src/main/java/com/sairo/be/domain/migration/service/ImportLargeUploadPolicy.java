package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.response.ImportBatchListResponse.LargeUpload;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportLargeUploadPolicy {

  public static final int PART_BYTES = 3 * 1024 * 1024;
  private static final long HIGHEST_MAX_BYTES = 200L * 1024 * 1024;
  private static final int HIGHEST_MAX_ROWS = 10_000_000;
  public static final int MAX_ACTIVE_PER_OFFICE = 2;
  public static final Duration IDLE_LIMIT = Duration.ofHours(24);
  public static final List<String> EXTENSIONS = List.of("csv", "xlsx");

  private final boolean enabled;
  private final boolean xls;
  private final long maxBytes;
  private final int maxRows;

  boolean supports(String extension) {
    return EXTENSIONS.contains(extension) || (xls && "xls".equals(extension));
  }

  public ImportLargeUploadPolicy(
      @Value("${sairo.import.large-upload-enabled:false}") boolean enabled,
      @Value("${sairo.import.xls-chunks-enabled:false}") boolean xls,
      @Value("${sairo.import.large-upload-max-bytes:52428800}") long maxBytes,
      @Value("${sairo.import.large-upload-max-rows:1000000}") int maxRows,
      ImportSessionPolicy sessions) {
    if (maxRows < 1 || maxRows > HIGHEST_MAX_ROWS) {
      throw new IllegalArgumentException(
          "sairo.import.large-upload-max-rows는 1부터 " + HIGHEST_MAX_ROWS + "까지입니다.");
    }
    this.maxRows = maxRows;
    if (maxBytes < 1 || maxBytes > HIGHEST_MAX_BYTES) {
      throw new IllegalArgumentException(
          "sairo.import.large-upload-max-bytes는 1부터 " + HIGHEST_MAX_BYTES + "까지입니다.");
    }
    this.maxBytes = maxBytes;
    this.xls = xls;
    this.enabled = enabled && sessions.enabled();
  }

  public boolean enabled() {
    return enabled;
  }

  int maxRows() {
    return maxRows;
  }

  long maxBytes(String extension) {
    return "xls".equals(extension) ? Math.min(SpreadsheetParser.MAX_BYTES, maxBytes) : maxBytes;
  }

  public LargeUpload describe() {
    return enabled
        ? new LargeUpload(
            PART_BYTES,
            maxBytes,
            maxRows,
            xls ? List.of("csv", "xlsx", "xls") : EXTENSIONS,
            xls ? maxBytes("xls") : null)
        : null;
  }
}
