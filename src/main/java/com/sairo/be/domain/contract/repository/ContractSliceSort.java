package com.sairo.be.domain.contract.repository;

import com.sairo.be.domain.contract.entity.ContractRow;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.Seek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;

public final class ContractSliceSort {

  public static final String CREATED_AT = "c.created_at";
  static final String SIGNED_DATE = "c.signed_date";
  static final String BALANCE_DUE_DATE = "c.balance_due_date";

  public static final LocalDate FIRST_DATE = LocalDate.of(1, 1, 1);
  public static final LocalDate LAST_DATE = LocalDate.of(9999, 12, 31);

  private static final Instant UNDATED = Instant.ofEpochSecond(253_402_300_799L);
  private static final Map<String, String> COLUMNS =
      Map.of(
          "createdAt", CREATED_AT,
          "signedDate", SIGNED_DATE,
          "balanceDueDate", BALANCE_DUE_DATE);

  private ContractSliceSort() {}

  public static ListSort parse(String raw) {
    ListSort sort = ListSort.parse(raw, COLUMNS);
    return sort == null ? new ListSort(CREATED_AT, true) : sort;
  }

  public static Object key(ListSort sort, ContractRow contract) {
    return switch (sort.column()) {
      case SIGNED_DATE -> dateKey(contract.values().signedDate());
      case BALANCE_DUE_DATE -> dateKey(contract.values().balanceDueDate());
      default -> contract.createdAt();
    };
  }

  static boolean dated(ListSort sort) {
    return !CREATED_AT.equals(sort.column());
  }

  static ListSort withinCursorRange(ListSort sort) {
    return new ListSort(
        "LEAST(GREATEST(" + sort.column() + ", DATE '0001-01-01'), DATE '9999-12-31')",
        sort.descending());
  }

  static String undatedCondition(String column) {
    return SIGNED_DATE.equals(column)
        ? " AND c.signed_date IS NULL AND c.contract_status = 'DRAFT'"
        : " AND " + column + " IS NULL";
  }

  static boolean undated(Seek.Position position) {
    return UNDATED.equals(position.value());
  }

  static Seek.Position datePosition(Seek.Position position) {
    return new Seek.Position(
        position.before(),
        LocalDate.ofInstant((Instant) position.value(), ZoneOffset.UTC),
        position.id());
  }

  private static Instant dateKey(LocalDate date) {
    if (date == null) {
      return UNDATED;
    }
    LocalDate within =
        date.isBefore(FIRST_DATE) ? FIRST_DATE : date.isAfter(LAST_DATE) ? LAST_DATE : date;
    return within.atStartOfDay(ZoneOffset.UTC).toInstant();
  }
}
