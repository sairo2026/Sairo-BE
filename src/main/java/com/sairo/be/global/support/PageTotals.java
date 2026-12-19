package com.sairo.be.global.support;

/** 일치 건수를 상한까지만 센 목록의 총건수와 다음 쪽 유무를 정한다. */
public final class PageTotals {

  public static final int CAP = BoundedCount.MAX_LIMIT;

  public record Resolved(long totalElements, boolean capped, boolean hasNext) {}

  private PageTotals() {}

  /**
   * @param probeTotal 상한+1까지만 센 일치 건수
   * @param fetchedRows 쪽 크기+1로 읽은 행 수
   * @param size 쪽 크기
   * @param offset 읽기 시작 위치
   */
  public static Resolved resolve(long probeTotal, int fetchedRows, int size, long offset) {
    int items = Math.min(fetchedRows, size);
    boolean hasNext = fetchedRows > size;
    if (probeTotal <= CAP) {
      return new Resolved(probeTotal, false, hasNext);
    }
    if (hasNext) {
      return new Resolved(Math.max(CAP + 1L, offset + size + 1L), true, true);
    }
    if (items == 0) {
      return new Resolved(Math.max(CAP + 1L, offset + 1L), true, false);
    }
    long exact = offset + items;
    return new Resolved(exact, exact > CAP, false);
  }
}
