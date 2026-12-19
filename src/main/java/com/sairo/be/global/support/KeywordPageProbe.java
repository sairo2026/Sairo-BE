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

  /**
   * 정확 건수 트랜잭션에서만 비트맵 힙 읽기를 미리 요청하는 개수. 전역 설정은 건드리지 않고 posix_fadvise가 없는 서버(리눅스가 아닌 곳)에서는 0으로 둔다.
   */
  public static final int EXACT_COUNT_IO_CONCURRENCY = 32;

  public static void useCustomPlans(JdbcClient jdbcClient) {
    jdbcClient
        .sql("SELECT set_config('plan_cache_mode', 'force_custom_plan', true)")
        .query()
        .singleValue();
  }

  public static void useKeywordListPlans(JdbcClient jdbcClient) {
    jdbcClient
        .sql(
            "SELECT set_config('plan_cache_mode', 'force_custom_plan', true),"
                + " set_config('effective_io_concurrency',"
                + " CASE WHEN position('linux' IN lower(version())) > 0 THEN :ioConcurrency"
                + " ELSE '0' END, true)")
        .param("ioConcurrency", String.valueOf(EXACT_COUNT_IO_CONCURRENCY))
        .query((rs, rowNumber) -> rs.getString(2))
        .single();
  }

  /** 작업용 정확 건수 트랜잭션이다. 표지가 있으면 접속 이름에 달아 취소할 때 이 질의만 찾을 수 있게 한다. */
  public static void prepareExactCount(JdbcClient jdbcClient, long timeoutMillis, String marker) {
    jdbcClient
        .sql(
            "SELECT set_config('plan_cache_mode', 'force_custom_plan', true),"
                + " set_config('statement_timeout', :timeout, true),"
                + " set_config('application_name', coalesce(:marker, current_setting('application_name')), true),"
                + " set_config('effective_io_concurrency',"
                + " CASE WHEN position('linux' IN lower(version())) > 0 THEN :ioConcurrency"
                + " ELSE '0' END, true)")
        .param("timeout", timeoutMillis + "ms")
        .param("marker", marker)
        .param("ioConcurrency", String.valueOf(EXACT_COUNT_IO_CONCURRENCY))
        .query((rs, rowNumber) -> rs.getString(2))
        .single();
  }

  /**
   * 트랜잭션 안의 키워드 확인 조회 한 문장만 표 순차 읽기 없이 계획하고 이전 설정으로 되돌린다. 조회가 실패해도 되돌리기를 시도하고, 트랜잭션이 이미 중단돼 되돌리지
   * 못하면 원래 예외에 덧붙여 던진다. 그 트랜잭션이 끝나면 설정도 함께 사라진다.
   */
  public static <T> T withoutSeqScan(JdbcClient jdbcClient, Supplier<T> query) {
    String previous =
        jdbcClient
            .sql(
                "SELECT current_setting('enable_seqscan') AS previous,"
                    + " set_config('enable_seqscan', 'off', true) AS applied")
            .query((rs, rowNum) -> rs.getString("previous"))
            .single();
    T result;
    try {
      result = query.get();
    } catch (RuntimeException failure) {
      try {
        restoreSeqScan(jdbcClient, previous);
      } catch (RuntimeException restoreFailure) {
        failure.addSuppressed(restoreFailure);
      }
      throw failure;
    }
    restoreSeqScan(jdbcClient, previous);
    return result;
  }

  private static void restoreSeqScan(JdbcClient jdbcClient, String previous) {
    jdbcClient
        .sql("SELECT set_config('enable_seqscan', :previous, true)")
        .param("previous", previous)
        .query()
        .singleValue();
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
