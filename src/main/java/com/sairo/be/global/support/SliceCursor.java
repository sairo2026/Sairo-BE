package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/** 목록 쪽 이동에 쓰는 위치 표지다. 정렬 키 값과 id만 담고 사무소·조건은 담지 않는다. */
public final class SliceCursor {

  public static final int MAX_LENGTH = 640;
  private static final long MIN_MICROS = -62_135_596_800L * 1_000_000L;
  private static final long MAX_MICROS = 253_402_300_799L * 1_000_000L;
  private static final String VERSION = "1";

  private SliceCursor() {}

  public static String encode(boolean before, ListSort sort, Object value, long id) {
    String key = columnKey(sort.column());
    String text =
        value instanceof Instant instant
            ? Long.toString(micros(instant))
            : Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
    return String.join(
        ".",
        VERSION,
        before ? "B" : "A",
        key,
        sort.descending() ? "D" : "A",
        text,
        Long.toString(id));
  }

  public static Seek.Position decode(String token, ListSort sort) {
    if (token == null || token.isEmpty() || token.length() > MAX_LENGTH) {
      throw invalid();
    }
    String[] parts = token.split("\\.", -1);
    if (parts.length != 6 || !VERSION.equals(parts[0])) {
      throw invalid();
    }
    boolean before;
    if ("A".equals(parts[1])) {
      before = false;
    } else if ("B".equals(parts[1])) {
      before = true;
    } else {
      throw invalid();
    }
    if (!parts[2].equals(columnKey(sort.column()))
        || !parts[3].equals(sort.descending() ? "D" : "A")) {
      throw invalid();
    }
    try {
      long id = Long.parseLong(parts[5]);
      if (id <= 0) {
        throw invalid();
      }
      Object value;
      if ("name".equals(parts[2])) {
        String name = new String(Base64.getUrlDecoder().decode(parts[4]), StandardCharsets.UTF_8);
        if (name.indexOf('\u0000') >= 0 || name.isEmpty()) {
          throw invalid();
        }
        value = name;
      } else {
        long micros = Long.parseLong(parts[4]);
        if (micros < MIN_MICROS || micros > MAX_MICROS) {
          throw invalid();
        }
        value = instant(micros);
      }
      return new Seek.Position(before, value, id);
    } catch (IllegalArgumentException | ArithmeticException e) {
      throw invalid();
    }
  }

  public static String columnKey(String column) {
    int dot = column.indexOf('.');
    return dot < 0 ? column : column.substring(dot + 1);
  }

  static long micros(Instant instant) {
    return Math.addExact(
        Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1_000L);
  }

  static Instant instant(long micros) {
    return Instant.ofEpochSecond(
        Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L);
  }

  private static BusinessException invalid() {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(new FieldErrorItem("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.")));
  }
}
