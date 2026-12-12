package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.billing.service.SystemJobFailure;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;

final class TermsNoticeEvent {

  static final String JOB_NAME = "terms-notice-event";
  static final String KEY_PREFIX = "terms-notice-event:";

  private TermsNoticeEvent() {}

  static String key(String docKind, String version, Instant effectiveAt) {
    return KEY_PREFIX + docKind + ":" + version + ":" + TimeRules.displayDate(effectiveAt);
  }

  /** 문서 종류·버전·시행일이 같은 약관 변경 안내를 게시 시점과 시행 전 안내 중 먼저 잡은 한 쪽만 보낸다. 선점은 고유 키로 원자적이다. */
  static void sendOnce(SystemJobRunService jobs, String key, Instant scheduledAt, Runnable send) {
    if (jobs.runOnce(JOB_NAME, null, key, scheduledAt, send)) {
      return;
    }
    if (jobs.statusOf(key).filter("FAILED"::equals).isPresent()) {
      throw new SystemJobFailure("TERMS_NOTICE_EVENT_FAILED");
    }
  }
}
