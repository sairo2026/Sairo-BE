package com.sairo.be.domain.ops.service;

import com.sairo.be.global.support.LogMasking;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class FileRetentionAuditDetail {

  private static final int MAX_REASON = 500;
  private static final String FILE = "[파일]";
  private static final Pattern LINE_CONTROL =
      Pattern.compile("[\\t\\n\\x0B\\f\\r\\x85\\u2028\\u2029]+");
  private static final String GAP = "[-.\\s()/_·–—]{0,3}";
  private static final Pattern PHONE =
      Pattern.compile(
          "(?<![0-9])(?<![0-9][-./])(?:\\((?=[0-9+]+\\)))?(?:\\+?82G\\(?0?\\)?G|0G)"
                  .replace("G", GAP)
              + "(?:1G[016789]|2|[3-6]G[1-5]|[78]G0|5G0(?:G[0-9])?)(?:G[0-9]){7,8}(?![0-9])"
                  .replace("G", GAP));
  private static final Pattern PATH =
      Pattern.compile(
          "(?U)[A-Za-z][A-Za-z0-9+.-]*://\\S+"
              + "|(?:(?<![A-Za-z0-9])[A-Za-z]:\\\\|\\\\\\\\)(?:[^\\\\\"<>|?*:]++\\\\)*+[^\\s\\\\\"<>|?*:]*"
              + "|(?<!\\S)/[^\\s/]+/\\S*"
              + "|(?<![A-Za-z0-9_./-])(?:(?:office-registration|import-batches|properties|contracts"
              + "|exports|attachments|support-inquiries|ops)/[A-Za-z0-9_.-]+/"
              + "|[A-Za-z][A-Za-z0-9_.-]*/(?=[A-Za-z_./-]*[0-9])[A-Za-z0-9_.-]+/)"
              + "[A-Za-z0-9_./-]*");
  private static final Pattern EXTENSION =
      Pattern.compile(
          "(?i)(?:\\.(?:pdf|jpe?g|png|gif|webp|heic|heif|tiff?|bmp|csv|xlsx?|hwpx?|docx?|pptx?|txt"
              + "|zip))+(?![A-Za-z0-9])");
  private static final Pattern BREAK = Pattern.compile("[<>|?*:\"“”‘’「」『』《》]|[,;.!?](?=\\s)");
  private static final String OPENERS = "\"“‘「『《<";
  private static final Pattern BRACKETS = Pattern.compile("[(\\[][^()\\[\\]]*[)\\]]");
  private static final Pattern GENERIC =
      Pattern.compile(
          "[-_0-9]*|[0-9].*|.*(?:계약서|신고서|신청서|확인서|설명서|동의서|위임장|등록증|신분증|자격증"
              + "|면허증|증명서|등본|초본|사본|원본|최종본?|수정본?|자료|서류|문서|파일|사진|스캔|명부|목록"
              + "|명단|내역|영수증|메모|서명|통장|도장|인감|본)[-_0-9]*");
  private static final Pattern LATIN = Pattern.compile("[A-Za-z0-9&'_-]+");
  private static final Pattern NAME =
      Pattern.compile(
          "[김이박최정강조윤장임한오서신권황안송전홍유고문양손배백허남심노하곽성차주우구민류나진지엄채원천방공현함변염여추도소석선설마길연위표명기반왕금옥육인맹제모탁국어은편용예봉사부][가-힣]{1,3}");
  private static final Set<String> ORDINARY =
      Set.of(
          "중", "및", "후", "건", "등", "시", "때", "뒤", "분", "또는", "그리고", "위해", "위한", "대한", "따른", "관련",
          "확인", "정산", "분쟁", "조정", "소송", "요청", "제출", "보관", "보류", "검토", "첨부", "정리", "해지", "해제", "연장",
          "회신", "통화", "사유", "이전", "기존", "신규", "추가", "임대인", "임차인", "매도인", "매수인", "중개사", "대표", "고객",
          "계약", "사무소", "공인중개사", "이용자", "신청인", "소유자", "담당자", "심사", "반려", "취소", "진행", "대기", "완료");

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
    line = PATH.matcher(line).replaceAll(FILE);
    line = maskFileNames(line);
    line = PHONE.matcher(line).replaceAll(found -> LogMasking.phone(found.group()));
    line = LogMasking.maskSensitive(line);
    return LogMasking.sanitizeForLog(line, MAX_REASON);
  }

  private static String maskFileNames(String line) {
    StringBuilder masked = new StringBuilder();
    int written = 0;
    Matcher extension = EXTENSION.matcher(line);
    while (extension.find()) {
      int start = fileNameStart(line, written, extension.start());
      if (start < extension.start()) {
        masked.append(line, written, start).append(FILE);
        written = extension.end();
      }
    }
    return masked.append(line, written, line.length()).toString();
  }

  private static int fileNameStart(String line, int from, int dot) {
    int limit = from;
    Matcher breaks = BREAK.matcher(line).region(from, dot);
    while (breaks.find()) {
      limit = breaks.end();
    }
    if (limit > from && OPENERS.indexOf(line.charAt(limit - 1)) >= 0) {
      return limit;
    }
    int start = wordStart(line, limit, dot);
    int end = dot;
    while (true) {
      int previousEnd = start;
      while (previousEnd > limit && Character.isWhitespace(line.charAt(previousEnd - 1))) {
        previousEnd--;
      }
      if (previousEnd <= limit) {
        return start;
      }
      int previous = wordStart(line, limit, previousEnd);
      if (!continues(line.substring(previous, previousEnd), line.substring(start, end))) {
        return start;
      }
      start = previous;
      end = previousEnd;
    }
  }

  private static int wordStart(String line, int limit, int end) {
    int depth = 0;
    int start = end;
    while (start > limit) {
      char current = line.charAt(start - 1);
      if (current == ')' || current == ']') {
        depth++;
      } else if ((current == '(' || current == '[') && depth > 0) {
        depth--;
      } else if (Character.isWhitespace(current) && depth == 0) {
        return start;
      }
      start--;
    }
    while (start < end && Character.isWhitespace(line.charAt(start))) {
      start++;
    }
    return start;
  }

  private static boolean continues(String previous, String word) {
    if (ORDINARY.contains(previous)) {
      return false;
    }
    return previous.length() == 1
        || GENERIC.matcher(BRACKETS.matcher(word).replaceAll("")).matches()
        || (LATIN.matcher(previous).matches() && LATIN.matcher(word).matches())
        || (NAME.matcher(previous).matches() && NAME.matcher(word).matches());
  }
}
