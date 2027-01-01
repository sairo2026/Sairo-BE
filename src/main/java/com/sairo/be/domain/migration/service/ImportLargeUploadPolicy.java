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
  public static final long MAX_BYTES = 200L * 1024 * 1024;
  public static final int MAX_ACTIVE_PER_OFFICE = 2;
  public static final Duration IDLE_LIMIT = Duration.ofHours(24);
  public static final List<String> EXTENSIONS = List.of("csv", "xlsx");

  private final boolean enabled;
  private final boolean xls;

  boolean supports(String extension) {
    return EXTENSIONS.contains(extension) || (xls && "xls".equals(extension));
  }

  public ImportLargeUploadPolicy(
      @Value("${sairo.import.large-upload-enabled:false}") boolean enabled,
      @Value("${sairo.import.xls-chunks-enabled:false}") boolean xls,
      ImportSessionPolicy sessions) {
    this.xls = xls;
    this.enabled = enabled && sessions.enabled();
  }

  public boolean enabled() {
    return enabled;
  }

  public LargeUpload describe() {
    return enabled
        ? new LargeUpload(
            PART_BYTES,
            MAX_BYTES,
            ImportPieceWriter.MAX_ROWS,
            xls ? List.of("csv", "xlsx", "xls") : EXTENSIONS,
            xls ? SpreadsheetParser.MAX_BYTES : null)
        : null;
  }
}
