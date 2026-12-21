package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PageTotalsTest {

  @Test
  void 상한_이하이면_일치_건수를_그대로_돌려준다() {
    var totals = PageTotals.resolve(9_999, 26, 25, 0);
    assertThat(totals.totalElements()).isEqualTo(9_999);
    assertThat(totals.capped()).isFalse();
    assertThat(totals.hasNext()).isTrue();
    var exactCap = PageTotals.resolve(10_000, 25, 25, 9_975);
    assertThat(exactCap.totalElements()).isEqualTo(10_000);
    assertThat(exactCap.capped()).isFalse();
    assertThat(exactCap.hasNext()).isFalse();
  }

  @Test
  void 상한을_넘고_다음_쪽이_있으면_상한_다음_값과_다음_쪽_끝_중_큰_값이다() {
    var first = PageTotals.resolve(10_001, 26, 25, 0);
    assertThat(first.totalElements()).isEqualTo(10_001);
    assertThat(first.capped()).isTrue();
    assertThat(first.hasNext()).isTrue();
    var deep = PageTotals.resolve(10_001, 101, 100, 12_500);
    assertThat(deep.totalElements()).isEqualTo(12_601);
    assertThat(deep.capped()).isTrue();
  }

  @Test
  void 마지막_쪽이면_정확한_건수를_돌려주고_상한을_넘을_때만_capped이다() {
    var last = PageTotals.resolve(10_001, 1, 25, 10_000);
    assertThat(last.totalElements()).isEqualTo(10_001);
    assertThat(last.capped()).isTrue();
    assertThat(last.hasNext()).isFalse();
    var small = PageTotals.resolve(10_001, 25, 25, 9_975);
    assertThat(small.hasNext()).isFalse();
    assertThat(small.totalElements()).isEqualTo(10_000);
    assertThat(small.capped()).isFalse();
  }

  @Test
  void 끝을_넘은_빈_쪽도_총건수가_현재_쪽_시작_위치보다_작지_않다() {
    var beyond = PageTotals.resolve(10_001, 0, 25, 20_000);
    assertThat(beyond.totalElements()).isEqualTo(20_001);
    assertThat(beyond.capped()).isTrue();
    assertThat(beyond.hasNext()).isFalse();
    var near = PageTotals.resolve(10_001, 0, 25, 10_025);
    assertThat(near.totalElements()).isEqualTo(10_026);
    var small = PageTotals.resolve(10_001, 0, 25, 100);
    assertThat(small.totalElements()).isEqualTo(10_001);
    var exactEmpty = PageTotals.resolve(40, 0, 25, 100);
    assertThat(exactEmpty.totalElements()).isEqualTo(40);
    assertThat(exactEmpty.capped()).isFalse();
  }

  @Test
  void 앞으로_이동하면_총건수가_줄지_않는다() {
    long previous = 0;
    for (int page = 0; page < 200; page++) {
      long offset = page * 100L;
      int fetched = offset + 100 < 20_000 ? 101 : (int) (20_000 - offset);
      var totals = PageTotals.resolve(10_001, fetched, 100, offset);
      assertThat(totals.totalElements()).isGreaterThanOrEqualTo(previous);
      previous = totals.totalElements();
    }
  }

  @Test
  void 총건수는_항상_현재_쪽까지_확인된_행_수_이상이다() {
    for (long offset : new long[] {0, 25, 9_975, 10_000, 54_321}) {
      for (int fetched : new int[] {0, 1, 25, 26}) {
        var totals = PageTotals.resolve(10_001, fetched, 25, offset);
        assertThat(totals.totalElements()).isGreaterThanOrEqualTo(offset + Math.min(fetched, 25));
        assertThat(totals.totalElements()).isGreaterThanOrEqualTo(offset);
      }
    }
  }
}
