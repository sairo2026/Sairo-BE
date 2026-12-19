package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/** 쪽 번호·cursor·끝으로 이동 중 하나로 정한 목록 읽기 방식과 그 결과의 앞뒤 표지를 만든다. */
public record SliceNavigation(Seek seek, ListSort effective, boolean seekMode) {

  public static final String EDGE_LAST = "LAST";

  public record Result<R>(
      List<R> rows, boolean hasNext, boolean hasPrevious, String nextCursor, String prevCursor) {}

  /** 쪽 번호 방식이면 seek 없이 돌려준다. page와 cursor는 같이 쓸 수 없다. */
  public static SliceNavigation of(
      Integer requestedPage, String cursor, String edge, ListSort sort, String defaultColumn) {
    ListSort effective = sort == null ? new ListSort(defaultColumn, true) : sort;
    if (cursor == null && edge == null) {
      return new SliceNavigation(null, effective, false);
    }
    if (cursor != null && (edge != null || requestedPage != null)) {
      throw invalid("cursor", "cursor는 page나 edge와 함께 보낼 수 없습니다.");
    }
    if (edge != null && !EDGE_LAST.equals(edge)) {
      throw invalid("edge", "허용되지 않는 값입니다.");
    }
    if (edge != null && requestedPage != null) {
      throw invalid("edge", "edge는 page와 함께 보낼 수 없습니다.");
    }
    if (cursor == null) {
      return new SliceNavigation(Seek.of(sort, defaultColumn, true, null), effective, true);
    }
    Seek.Position position = SliceCursor.decode(cursor, effective);
    return new SliceNavigation(
        Seek.of(sort, defaultColumn, position.before(), position), effective, true);
  }

  /** 읽은 size+1행을 쪽 크기에 맞추고 이동 방식에 따라 순서·앞뒤 유무·표지를 정한다. */
  public <R> Result<R> finish(
      List<R> fetched,
      int size,
      Function<R, Object> keyOf,
      Function<R, Long> idOf,
      int requestedPage) {
    boolean more = fetched.size() > size;
    List<R> items = new ArrayList<>(fetched.subList(0, Math.min(fetched.size(), size)));
    boolean hasNext;
    boolean hasPrevious;
    if (!seekMode) {
      hasNext = more;
      hasPrevious = requestedPage > 0;
    } else if (seek.reverse()) {
      Collections.reverse(items);
      hasPrevious = more;
      hasNext = seek.position() != null;
    } else {
      hasNext = more;
      hasPrevious = true;
    }
    if (items.isEmpty()) {
      boolean cameWithCursor = seekMode && seek.position() != null;
      return new Result<>(
          items, false, cameWithCursor || (!seekMode && requestedPage > 0), null, null);
    }
    R first = items.get(0);
    R last = items.get(items.size() - 1);
    String next =
        hasNext ? SliceCursor.encode(false, effective, keyOf.apply(last), idOf.apply(last)) : null;
    String previous =
        hasPrevious
            ? SliceCursor.encode(true, effective, keyOf.apply(first), idOf.apply(first))
            : null;
    return new Result<>(items, hasNext, hasPrevious, next, previous);
  }

  public static Object key(ListSort sort, Instant updatedAt, Instant createdAt, String name) {
    return switch (SliceCursor.columnKey(sort.column())) {
      case "created_at" -> createdAt;
      case "name" -> name;
      default -> updatedAt;
    };
  }

  private static BusinessException invalid(String field, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(new FieldErrorItem(field, FieldErrorCode.INVALID_VALUE, message)));
  }
}
