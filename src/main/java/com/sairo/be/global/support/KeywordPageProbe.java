package com.sairo.be.global.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 일치 행을 상한까지만 모아 총건수와 쪽의 식별자를 한 번에 읽은 결과. */
public record KeywordPageProbe(long total, List<Long> ids) {

  /** 이 트랜잭션 안의 조회가 범용 계획 대신 매번 값에 맞는 계획을 쓰도록 한다. */
  public static final long EXACT_COUNT_TIMEOUT_MILLIS = 15_000;

  public static void useCustomPlans(JdbcClient jdbcClient) {
    jdbcClient
        .sql("SELECT set_config('plan_cache_mode', 'force_custom_plan', true)")
        .query()
        .singleValue();
  }

  public static void limitExactCount(JdbcClient jdbcClient) {
    jdbcClient
        .sql("SELECT set_config('statement_timeout', :timeout, true)")
        .param("timeout", EXACT_COUNT_TIMEOUT_MILLIS + "ms")
        .query()
        .singleValue();
  }

  /** 트랜잭션 안의 키워드 확인 조회 한 문장만 표 순차 읽기 없이 계획하고 이전 설정으로 되돌린다. 실패하면 트랜잭션과 함께 설정도 되돌아간다. */
  public static <T> T withoutSeqScan(JdbcClient jdbcClient, Supplier<T> query) {
    String previous =
        jdbcClient
            .sql(
                "SELECT current_setting('enable_seqscan') AS previous,"
                    + " set_config('enable_seqscan', 'off', true) AS applied")
            .query((rs, rowNum) -> rs.getString("previous"))
            .single();
    T result = query.get();
    jdbcClient
        .sql("SELECT set_config('enable_seqscan', :previous, true)")
        .param("previous", previous)
        .query()
        .singleValue();
    return result;
  }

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
