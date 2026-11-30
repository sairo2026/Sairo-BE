package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.visit.repository.ScheduleBusyRepository.BusyVisit;
import com.sairo.be.domain.visit.service.VisitFeasibility.Hit;
import com.sairo.be.domain.visit.service.VisitFeasibility.HitKind;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 고객 자원도 신청 방문 뒤의 이동 구간까지 점유로 보고 충돌을 검사하는지 확인한다. */
class VisitFeasibilityCustomerTravelTest {

  private static Instant t(String hhmm) {
    return Instant.parse("2030-01-01T" + hhmm + ":00Z");
  }

  private static BusyVisit busy(String from, String to) {
    return new BusyVisit(1L, 2L, 3L, 4L, 5L, t(from), t(to), null, null);
  }

  @Test
  void 새_방문_뒤_이동_구간이_고객의_다른_확정_방문과_겹치면_고객_충돌이다() {
    List<Hit> hits =
        VisitFeasibility.busyHits(
            t("10:00"), t("10:30"), 20, List.of(), List.of(busy("10:40", "11:10")), List.of());

    assertThat(hits).extracting(Hit::kind).contains(HitKind.CUSTOMER_OVERLAP);
  }

  @Test
  void 같은_조건에서_담당_중개사는_이동_시간_충돌로_본다() {
    List<Hit> hits =
        VisitFeasibility.busyHits(
            t("10:00"), t("10:30"), 20, List.of(busy("10:40", "11:10")), List.of(), List.of());

    assertThat(hits).singleElement().extracting(Hit::rule).isEqualTo("TRAVEL_CONFLICT");
  }
}
