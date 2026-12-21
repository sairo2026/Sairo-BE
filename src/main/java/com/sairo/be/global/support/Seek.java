package com.sairo.be.global.support;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * 정렬 키와 id로 위치를 잡는 목록 조회 계획이다. cursor가 없으면 정렬만 정하고(끝에서 읽기), 있으면 그 행의 앞이나 뒤에서 읽는다. 정렬은 항상 id 내림차순으로
 * 같은 키를 가른다.
 */
public record Seek(ListSort sort, boolean reverse, Position position) {

  /** 기준 행의 정렬 키 값과 id. before가 참이면 기준 행보다 앞의 행을 읽는다. */
  public record Position(boolean before, Object value, long id) {}

  public static final String VALUE = "seekValue";
  public static final String ID = "seekId";

  public static Seek of(
      ListSort requested, String defaultColumn, boolean reverse, Position position) {
    ListSort sort = requested == null ? new ListSort(defaultColumn, true) : requested;
    return new Seek(sort, reverse, position);
  }

  public String orderBy(String idColumn) {
    boolean descending = sort.descending() != reverse;
    return sort.column()
        + (descending ? " DESC" : " ASC")
        + ", "
        + idColumn
        + (reverse ? " ASC" : " DESC");
  }

  public String predicate(String idColumn) {
    if (position == null) {
      return "";
    }
    boolean descending = sort.descending();
    boolean before = position.before();
    String main = descending != before ? " < " : " > ";
    String tie = before ? " > " : " < ";
    return " AND "
        + sort.column()
        + main.stripTrailing()
        + "= :"
        + VALUE
        + " AND ("
        + sort.column()
        + main
        + ":"
        + VALUE
        + " OR "
        + idColumn
        + tie
        + ":"
        + ID
        + ")";
  }

  public void bind(Map<String, Object> params) {
    if (position == null) {
      return;
    }
    Object value = position.value();
    params.put(
        VALUE,
        value instanceof Instant instant
            ? OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)
            : value);
    params.put(ID, position.id());
  }

  public boolean timeKey() {
    return !sort.column().endsWith(".name");
  }
}
