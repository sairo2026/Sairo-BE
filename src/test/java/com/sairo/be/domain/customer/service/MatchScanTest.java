package com.sairo.be.domain.customer.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class MatchScanTest {

  private static MatchScan.Source<Integer, Integer> numbers(
      int last, int window, IntPredicate matches, AtomicInteger windows) {
    return new MatchScan.Source<>() {
      @Override
      public Optional<Integer> windowEnd(Integer after) {
        windows.incrementAndGet();
        int end = (after == null ? 0 : after) + window;
        return end <= last ? Optional.of(end) : Optional.empty();
      }

      @Override
      public List<Integer> rows(Integer after, Integer through, int limit) {
        return IntStream.rangeClosed(
                (after == null ? 0 : after) + 1, through == null ? last : through)
            .filter(matches)
            .boxed()
            .limit(limit)
            .toList();
      }
    };
  }

  private static MatchScan.Slice<Integer, Integer, Integer> page(
      MatchScan.Source<Integer, Integer> source,
      Integer after,
      int size,
      IntPredicate kept,
      BooleanSupplier stop) {
    return MatchScan.collect(
        source,
        after,
        size,
        row -> row,
        rows -> rows.stream().filter(kept::test).map(row -> Map.entry(row, row)).toList(),
        stop);
  }

  @Test
  void 시간이_많이_지나면_살핀_구간까지만_주고_이어_부르면_모두_찾는다() {
    var windows = new AtomicInteger();
    var source = numbers(95, 10, n -> n % 40 == 0, windows);
    List<Integer> found = new ArrayList<>();
    Integer after = null;
    int calls = 0;
    boolean more = true;
    while (more) {
      windows.set(0);
      var slice = page(source, after, 25, n -> true, () -> true);
      assertThat(windows.get()).isEqualTo(1);
      slice.items().forEach(entry -> found.add(entry.getKey()));
      more = slice.hasNext();
      after = slice.next();
      calls++;
    }
    assertThat(calls).isEqualTo(10);
    assertThat(found).containsExactly(40, 80);
  }

  @Test
  void 이어_부르면_빠짐과_겹침_없이_모두_찾고_한_번에_살피는_구간은_다섯을_넘지_않는다() {
    for (int size : new int[] {1, 3, 25}) {
      for (int gap : new int[] {1, 7, 260}) {
        var windows = new AtomicInteger();
        var source = numbers(1_000, 10, n -> n % gap == 0, windows);
        List<Integer> found = new ArrayList<>();
        Integer after = null;
        boolean more = true;
        while (more) {
          windows.set(0);
          var slice = page(source, after, size, n -> n % 14 != 0, () -> false);
          assertThat(windows.get()).isLessThanOrEqualTo(MatchScan.MAX_WINDOWS);
          assertThat(slice.items()).hasSizeLessThanOrEqualTo(size);
          assertThat(slice.next() != null).isEqualTo(slice.hasNext());
          slice.items().forEach(entry -> found.add(entry.getKey()));
          more = slice.hasNext();
          after = slice.next();
        }
        assertThat(found)
            .as("size=%d gap=%d", size, gap)
            .containsExactlyElementsOf(
                IntStream.rangeClosed(1, 1_000)
                    .filter(n -> n % gap == 0 && n % 14 != 0)
                    .boxed()
                    .toList());
      }
    }
  }
}
