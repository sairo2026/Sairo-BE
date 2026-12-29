package com.sairo.be.domain.property.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.TimeRules;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;

final class AdInput {

  private static final int URL_MAX = 500;
  private static final Duration CLOCK_SKEW = Duration.ofMinutes(1);

  private AdInput() {}

  static void requireVersion(Long current, String ifMatch) {
    if (current == null) {
      if (ifMatch != null && !ifMatch.isBlank()) {
        throw BusinessException.versionConflict(0);
      }
      return;
    }
    if (IfMatchVersion.parse(ifMatch) != current) {
      throw BusinessException.versionConflict(current);
    }
  }

  static <E extends Enum<E>> E enumValue(String field, Class<E> type, String value) {
    if (value == null) {
      return null;
    }
    try {
      return Enum.valueOf(type, value);
    } catch (IllegalArgumentException e) {
      throw invalid(field, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
  }

  static LocalDate month(String field, String value) {
    try {
      YearMonth month = YearMonth.parse(value);
      if (month.getYear() < 2000 || month.getYear() > 2100) {
        throw invalid(field, FieldErrorCode.OUT_OF_RANGE, "2000년부터 2100년까지만 적을 수 있습니다.");
      }
      return month.atDay(1);
    } catch (DateTimeParseException e) {
      throw invalid(field, FieldErrorCode.INVALID_FORMAT, "yyyy-MM 형식이어야 합니다.");
    }
  }

  static Instant pastOrNow(String field, OffsetDateTime value, Instant notBefore, Instant now) {
    if (value == null) {
      return now;
    }
    Instant instant = value.toInstant().truncatedTo(ChronoUnit.MICROS);
    if (instant.isAfter(now.plus(CLOCK_SKEW))
        || (notBefore != null && instant.isBefore(notBefore.truncatedTo(ChronoUnit.MINUTES)))) {
      throw invalid(field, FieldErrorCode.OUT_OF_RANGE, "앞선 기록보다 빠르거나 아직 오지 않은 시각입니다.");
    }
    return instant;
  }

  static LocalDate pastOrToday(String field, LocalDate value, LocalDate notBefore, Instant now) {
    if (value.isAfter(TimeRules.displayDate(now)) || value.isBefore(notBefore)) {
      throw invalid(field, FieldErrorCode.OUT_OF_RANGE, "광고를 확인한 날부터 오늘까지만 적을 수 있습니다.");
    }
    return value;
  }

  static String url(String field, String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String text = value.strip();
    if (text.length() > URL_MAX) {
      throw invalid(field, FieldErrorCode.TOO_LONG, URL_MAX + "자 이하로 입력해야 합니다.");
    }
    try {
      URI uri = new URI(text);
      if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
          && uri.getHost() != null
          && uri.getUserInfo() == null) {
        return text;
      }
    } catch (URISyntaxException e) {
      throw invalid(field, FieldErrorCode.INVALID_FORMAT, "http 또는 https 주소여야 합니다.");
    }
    throw invalid(field, FieldErrorCode.INVALID_FORMAT, "http 또는 https 주소여야 합니다.");
  }

  static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
