package com.sairo.be.domain.ops.service;

import com.sairo.be.global.support.LogMasking;
import java.util.regex.Pattern;

final class FileRetentionAuditDetail {

  private static final int MAX_REASON = 500;
  private static final String FILE = "[파일]";
  private static final Pattern LINE_CONTROL =
      Pattern.compile("[\\t\\n\\x0B\\f\\r\\x85\\u2028\\u2029]+");
  private static final Pattern PHONE =
      Pattern.compile(
          "(?<![0-9])(?<![0-9][-.])(?:\\+82|0)(?:[-.\\s]*[0-9]){8,10}(?![-.\\s]*[0-9])");
  private static final Pattern PATH =
      Pattern.compile(
          "(?U)[A-Za-z][A-Za-z0-9+.-]*://\\S+"
              + "|(?:(?<![A-Za-z0-9])[A-Za-z]:\\\\|\\\\\\\\)(?:[^\\\\\"<>|?*:]++\\\\)*+[^\\s\\\\\"<>|?*:]*"
              + "|(?<!\\S)/[^\\s/]+/\\S*"
              + "|(?<![A-Za-z0-9_./-])(?:(?:office-registration|import-batches|properties|contracts"
              + "|exports|attachments|support-inquiries|ops)/[A-Za-z0-9_.-]+/"
              + "|[A-Za-z][A-Za-z0-9_.-]*/(?=[A-Za-z_./-]*[0-9])[A-Za-z0-9_.-]+/)"
              + "[A-Za-z0-9_./-]*");
  private static final Pattern FILE_NAME =
      Pattern.compile(
          "(?iU)(?!\\s)(?:(?![,;.!?]\\s)[^\"“”<>|?*:]){1,255}?\\.(?:pdf|jpe?g|png|gif|webp|heic"
              + "|heif|tiff?|bmp|csv|xlsx?|hwpx?|docx?|pptx?|txt|zip)(?![A-Za-z0-9])");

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
    String line = LINE_CONTROL.matcher(reason.strip()).replaceAll(" ");
    line = LogMasking.sanitizeForLog(line, line.length());
    line = PHONE.matcher(line).replaceAll(found -> LogMasking.phone(found.group()));
    line = LogMasking.maskSensitive(line);
    line = PATH.matcher(line).replaceAll(FILE);
    line = FILE_NAME.matcher(line).replaceAll(FILE);
    return LogMasking.sanitizeForLog(line, MAX_REASON);
  }
}
