package com.sairo.be.domain.customer.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

final class MatchScan {

  static final int WINDOW = 2_000;
  static final int MAX_WINDOWS = 5;

  interface Source<K, R> {

    Optional<K> windowEnd(K after);

    List<R> rows(K after, K through, int limit);
  }

  record Slice<K, R, V>(List<Map.Entry<R, V>> items, boolean hasNext, K next) {}

  private MatchScan() {}

  static <K, R, V> Slice<K, R, V> collect(
      Source<K, R> source,
      K start,
      int size,
      Function<R, K> keyOf,
      Function<List<R>, List<Map.Entry<R, V>>> resolve,
      BooleanSupplier stop) {
    List<Map.Entry<R, V>> items = new ArrayList<>();
    K after = start;
    for (int window = 0; window < MAX_WINDOWS; window++) {
      K through = source.windowEnd(after).orElse(null);
      List<R> rows = source.rows(after, through, size + 1);
      items.addAll(resolve.apply(rows));
      if (items.size() > size) {
        List<Map.Entry<R, V>> page = List.copyOf(items.subList(0, size));
        return new Slice<>(page, true, keyOf.apply(page.getLast().getKey()));
      }
      if (rows.size() > size) {
        after = keyOf.apply(rows.getLast());
      } else if (through == null) {
        return new Slice<>(List.copyOf(items), false, null);
      } else {
        after = through;
      }
      if (stop.getAsBoolean()) {
        break;
      }
    }
    return new Slice<>(List.copyOf(items), true, after);
  }
}
