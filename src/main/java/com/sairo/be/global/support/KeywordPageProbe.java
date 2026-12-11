package com.sairo.be.global.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** 일치 행을 상한까지만 모아 총건수와 쪽의 식별자를 한 번에 읽은 결과. */
public record KeywordPageProbe(long total, List<Long> ids) {

  public static KeywordPageProbe read(ResultSet rs) throws SQLException {
    List<Long> ids = new ArrayList<>();
    java.sql.Array array = rs.getArray("ids");
    if (array != null) {
      for (Object id : (Object[]) array.getArray()) {
        ids.add(((Number) id).longValue());
      }
    }
    return new KeywordPageProbe(rs.getLong("total"), ids);
  }

  /** 모은 행에서 정렬에 필요한 열만 남기기 위한 선택 목록 조각이다. */
  public static String sortColumns(String alias, ListSort sort) {
    if (sort == null || sort.column().equals(alias + ".updated_at")) {
      return alias + ".id, " + alias + ".updated_at";
    }
    return alias + ".id, " + alias + ".updated_at, " + sort.column();
  }
}
