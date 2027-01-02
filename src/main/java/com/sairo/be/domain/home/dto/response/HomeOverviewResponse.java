package com.sairo.be.domain.home.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public record HomeOverviewResponse(
    LocalDate date,
    List<OverviewItem> priority,
    @Schema(description = "우선순위 항목이 10건보다 많으면 true") boolean priorityHasMore,
    OverviewSection today,
    OverviewSection overdue,
    OverviewSection waiting,
    OverviewSection recent,
    @Schema(description = "예정일이 오늘이거나 지난 재연락 업무. today와 overdue에도 같은 업무가 있다")
        OverviewSection recontact) {

  public record OverviewSection(List<OverviewItem> items, boolean hasMore) {}

  public record OverviewItem(
      @Schema(
              allowableValues = {
                "TASK",
                "VISIT",
                "COORDINATION",
                "VISIT_REQUEST",
                "CUSTOMER",
                "PROPERTY",
                "CONTRACT"
              })
          String kind,
      Long id,
      @Schema(description = "방문 항목, 방문 신청, 방문으로 생긴 업무가 속한 방문 조율", nullable = true) Long parentId,
      @Schema(nullable = true) LocalDate date,
      @Schema(nullable = true) OffsetDateTime at,
      String title,
      @Schema(nullable = true) String subtitle,
      @Schema(nullable = true) String status,
      @Schema(
              nullable = true,
              allowableValues = {
                "VISIT_PROBLEM",
                "VISIT_TODAY",
                "OVERDUE",
                "DUE_TODAY",
                "CUSTOMER_TIME",
                "VISIT_CONFIRM",
                "APPROVER_ANSWER"
              })
          String reason,
      @Schema(nullable = true) Long assigneeMembershipId,
      @Schema(nullable = true) String assigneeName,
      @Schema(
              nullable = true,
              allowableValues = {"MANUAL", "VISIT", "CONTRACT_BALANCE", "CONTRACT_MATURITY"},
              description = "TASK에서 업무가 생긴 곳. 다른 종류에서는 null")
          String sourceType,
      @Schema(
              nullable = true,
              description =
                  "VISIT이면 방문 일정 항목, CONTRACT_BALANCE와 CONTRACT_MATURITY면 계약 번호. 볼 수 없으면 null")
          Long sourceId,
      @Schema(
              nullable = true,
              allowableValues = {"HIGH", "NORMAL", "LOW"},
              description = "TASK에서 업무의 중요도. 다른 종류에서는 null")
          String importance,
      @Schema(
              nullable = true,
              allowableValues = {"NOT_ISSUED", "OPEN", "EXPIRED"},
              description =
                  "reason이 CUSTOMER_TIME일 때 고객 시간 링크의 상태. NOT_ISSUED는 쓸 수 있는 링크가 없음, OPEN은 고객의 답을"
                      + " 기다림, EXPIRED는 답을 받지 못한 채 링크 기한이 지남. 그 밖에는 null")
          String customerLinkState) {}
}
