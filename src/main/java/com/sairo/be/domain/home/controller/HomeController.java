package com.sairo.be.domain.home.controller;

import com.sairo.be.domain.home.dto.response.HomeCalendarResponse;
import com.sairo.be.domain.home.dto.response.HomeSummaryResponse;
import com.sairo.be.domain.home.service.HomeSummaryService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "HOME", description = "홈 대시보드")
public class HomeController {

  private final HomeSummaryService summaryService;

  public HomeController(HomeSummaryService summaryService) {
    this.summaryService = summaryService;
  }

  @Operation(
      summary = "홈 요약",
      description =
          "오늘 방문, 진행 중 조율, 조율 상태별 건수, 미완료 업무, 미읽음 알림, 이번 달 캘린더를 돌려준다. 중개보조원은 본인 담당만 집계한다."
              + " todayVisitLimit(1~100)을 주면 오늘 방문은 예정 시작 시각 순 앞쪽 그 수만큼만 돌려주고,"
              + " todayScheduledVisitCount는 언제나 오늘 방문 전체 건수다. 나머지는 방문 목록과 캘린더에서 볼 수 있다.")
  @GetMapping("/api/home")
  public HomeSummaryResponse summary(
      @AuthenticationPrincipal StaffPrincipal principal,
      @RequestParam(required = false) Integer todayVisitLimit) {
    return summaryService.summary(principal, todayVisitLimit);
  }

  @Operation(
      summary = "선택한 날짜의 방문·업무와 같은 달의 캘린더 집계",
      description =
          "visitLimit(1~100)을 주면 그날 방문을 예정 시작 시각 순으로 visitOffset(0 이상, 기본 0)부터 그 수만큼 돌려준다."
              + " visitTotal은 언제나 그날 방문 전체 건수다.")
  @GetMapping("/api/home/calendar")
  public HomeCalendarResponse dailyCalendar(
      @AuthenticationPrincipal StaffPrincipal principal,
      @RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate date,
      @RequestParam(required = false) Integer visitLimit,
      @RequestParam(required = false) Integer visitOffset) {
    return summaryService.dailyCalendar(principal, date, visitLimit, visitOffset);
  }
}
