package com.sairo.be.domain.home.repository;

import com.sairo.be.global.support.SharedTaskVisibility;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 현재 공유 중인 수동 업무만 제한한다. 대표와 본인 담당만 보는 제한 권한 직원은 기존 범위를 쓴다. */
public final class SharedTaskScope {

  private SharedTaskScope() {}

  public static String condition(Long viewer) {
    return SharedTaskVisibility.condition(viewer);
  }

  /** 변경 경로는 대상 업무 행을 먼저 잠근 뒤 현재 공유 상태를 다시 읽는다. */
  public static boolean denied(JdbcClient jdbc, long office, long task, long viewer) {
    return jdbc.sql(
            "SELECT NOT EXISTS (SELECT FROM task t WHERE t.office_id = :office AND t.id = :id"
                + SharedTaskVisibility.condition(viewer)
                + ")")
        .param("office", office)
        .param("id", task)
        .param("taskViewer", viewer)
        .query(Boolean.class)
        .single();
  }
}
