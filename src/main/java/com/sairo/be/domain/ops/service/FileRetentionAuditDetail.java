package com.sairo.be.domain.ops.service;

import com.sairo.be.global.support.LogMasking;
import java.util.regex.Pattern;

final class FileRetentionAuditDetail {

  private static final int MAX_REASON = 500;
  private static final String FILE = "[파일]";
  private static final String TOKEN = "[^\\s\"'(),]";
  private static final Pattern FILE_NAME =
      Pattern.compile(
          "(?iU)"
              + TOKEN
              + "+\\.(?:pdf|jpe?g|png|gif|webp|heic|heif|tiff?|bmp|csv|xlsx?|hwpx?|docx?"
              + "|pptx?|txt|zip)(?![A-Za-z0-9])");
  private static final Pattern PATH =
      Pattern.compile(
          "(?<!"
              + TOKEN
              + ")(?!\\d{2,4}/\\d{1,2}/\\d{1,2})(?:[A-Za-z]:\\\\"
              + TOKEN
              + "*|"
              + TOKEN
              + "*[/\\\\]"
              + TOKEN
              + "*[/\\\\]"
              + TOKEN
              + "*)");

  private FileRetentionAuditDetail() {}

  static String held(int days, String reason, String previousReason) {
    return "days=" + days + "; 사유=" + clean(reason) + previous(previousReason);
  }

  static String released(String reason, String previousReason) {
    return "사유="
        + (reason == null || reason.isBlank() ? "사유 없음" : clean(reason))
        + previous(previousReason);
  }

  private static String previous(String reason) {
    return reason == null ? "" : "; 이전 보류 사유=" + clean(reason);
  }

  private static String clean(String reason) {
    String masked = LogMasking.maskSensitive(reason.strip());
    masked = FILE_NAME.matcher(masked).replaceAll(FILE);
    masked = PATH.matcher(masked).replaceAll(FILE);
    return LogMasking.sanitizeForLog(masked, MAX_REASON);
  }
}
