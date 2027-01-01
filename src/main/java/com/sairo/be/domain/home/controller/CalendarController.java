package com.sairo.be.domain.home.controller;

import com.sairo.be.domain.home.dto.response.CalendarResponses.CalendarDays;
import com.sairo.be.domain.home.dto.response.CalendarResponses.CalendarItems;
import com.sairo.be.domain.home.service.CalendarService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/calendar")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "CALENDAR", description = "업무·방문·계약·정산 통합 달력")
public class CalendarController {

  private final CalendarService service;

  public CalendarController(CalendarService service) {
    this.service = service;
  }

  @Operation(
      summary = "기간의 날짜별 일정 건수",
      description =
          "from부터 to까지 최대 42일이다. types는 TASK, VISIT, CONTRACT, SETTLEMENT이고 생략하면 전부다."
              + " 중개보조원은 본인 담당 방문과 업무만 센다.")
  @GetMapping("/days")
  public ResponseEntity<CalendarDays> days(
      @RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate from,
      @RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate to,
      @RequestParam(required = false) List<String> types,
      @RequestParam(required = false) Long memberId,
      @RequestParam(required = false) Boolean includeDone,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.days(principal, from, to, types, memberId, Boolean.TRUE.equals(includeDone)));
  }

  @Operation(
      summary = "기간의 일정 항목",
      description = "날짜와 시각 순서이며 종일 일정이 먼저다. 상태는 원본의 현재 값이다. size는 25, 50, 100이다.")
  @GetMapping("/items")
  public ResponseEntity<CalendarItems> items(
      @RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate from,
      @RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate to,
      @RequestParam(required = false) List<String> types,
      @RequestParam(required = false) Long memberId,
      @RequestParam(required = false) Boolean includeDone,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            service.items(
                principal,
                from,
                to,
                types,
                memberId,
                Boolean.TRUE.equals(includeDone),
                cursor,
                PageQuery.of(null, size).size()));
  }
}
