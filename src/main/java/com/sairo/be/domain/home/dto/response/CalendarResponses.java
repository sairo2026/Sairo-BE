package com.sairo.be.domain.home.dto.response;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;

public final class CalendarResponses {

  private CalendarResponses() {}

  public record CalendarDays(LocalDate from, LocalDate to, List<Day> days) {}

  public record Day(LocalDate date, long tasks, long visits, long contracts, long settlements) {}

  public record CalendarItems(
      List<Item> items, @Schema(nullable = true) String nextCursor, boolean hasNext) {}

  public record Item(
      @Schema(
              allowableValues = {
                "TASK",
                "VISIT",
                "CONTRACT_SIGNED",
                "PAYMENT_DUE",
                "BALANCE_DUE",
                "LEASE_START",
                "LEASE_END",
                "FEE_DUE"
              })
          String kind,
      Long id,
      @Schema(description = "방문은 방문 조율, 계약 일정은 계약의 식별자", nullable = true) Long parentId,
      LocalDate date,
      @Schema(nullable = true) @JsonFormat(pattern = "HH:mm") LocalTime time,
      @Schema(nullable = true) OffsetDateTime startAt,
      @Schema(nullable = true) OffsetDateTime endAt,
      String title,
      String status,
      boolean done,
      Long assigneeMembershipId,
      String assigneeName,
      @Schema(
              nullable = true,
              allowableValues = {"RECONTACT", "SITE_VISIT"},
              description = "TASK에서 업무의 종류. SITE_VISIT은 기능이 켜진 때만")
          String taskKind) {}
}
