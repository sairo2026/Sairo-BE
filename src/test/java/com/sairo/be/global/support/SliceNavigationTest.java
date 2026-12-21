package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SliceNavigationTest {

  private static final ListSort UPDATED = new ListSort("c.updated_at", true);

  private static List<Long> rows(int count) {
    List<Long> rows = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      rows.add((long) (1000 - i));
    }
    return rows;
  }

  private static SliceNavigation.Result<Long> finish(
      SliceNavigation navigation, int fetched, int page) {
    return navigation.finish(
        rows(fetched),
        25,
        id -> Instant.parse("2026-12-19T01:02:03Z").minusSeconds(id),
        id -> id,
        page);
  }

  private static String cursor(boolean before) {
    return SliceCursor.encode(before, UPDATED, Instant.parse("2026-12-19T01:02:03Z"), 500L);
  }

  @Test
  void 비어_있지_않은_쪽은_앞뒤가_있다고_하면_해당_표지를_반드시_함께_준다() {
    List<SliceNavigation> modes =
        List.of(
            SliceNavigation.of(null, null, null, null, "c.updated_at"),
            SliceNavigation.of(40, null, null, null, "c.updated_at"),
            SliceNavigation.of(null, cursor(false), null, null, "c.updated_at"),
            SliceNavigation.of(null, cursor(true), null, null, "c.updated_at"),
            SliceNavigation.of(null, null, "LAST", null, "c.updated_at"));
    for (SliceNavigation navigation : modes) {
      for (int fetched : new int[] {1, 24, 25, 26}) {
        for (int page : new int[] {0, 7}) {
          var result = finish(navigation, fetched, page);
          assertThat(result.rows()).isNotEmpty();
          if (result.hasPrevious()) {
            assertThat(result.prevCursor()).isNotNull();
          } else {
            assertThat(result.prevCursor()).isNull();
          }
          if (result.hasNext()) {
            assertThat(result.nextCursor()).isNotNull();
          } else {
            assertThat(result.nextCursor()).isNull();
          }
        }
      }
    }
  }

  @Test
  void 빈_쪽만_이전이_있어도_이전_표지가_없을_수_있다() {
    var beyondEnd = finish(SliceNavigation.of(40, null, null, null, "c.updated_at"), 0, 40);
    assertThat(beyondEnd.rows()).isEmpty();
    assertThat(beyondEnd.hasPrevious()).isTrue();
    assertThat(beyondEnd.prevCursor()).isNull();
    var afterCursor =
        finish(SliceNavigation.of(null, cursor(false), null, null, "c.updated_at"), 0, 0);
    assertThat(afterCursor.hasPrevious()).isTrue();
    assertThat(afterCursor.prevCursor()).isNull();
  }
}
