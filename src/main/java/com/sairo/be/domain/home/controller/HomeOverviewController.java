package com.sairo.be.domain.home.controller;

import com.sairo.be.domain.home.dto.response.HomeOverviewResponse;
import com.sairo.be.domain.home.service.HomeOverviewService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/home")
@RequiresAccess(AccessPermission.STAFF)
@Tag(name = "HOME", description = "홈 오늘·할 일·우선순위·최근")
public class HomeOverviewController {

  private final HomeOverviewService service;

  public HomeOverviewController(HomeOverviewService service) {
    this.service = service;
  }

  @Operation(
      summary = "홈 한눈에 보기",
      description =
          "우선순위, 오늘, 기한 초과, 답변 대기, 최근 항목을 정해진 개수만 돌려준다. 건수는 세지 않고 hasMore로 더 있는지만 알린다."
              + " 중개보조원은 본인 담당만 본다.")
  @GetMapping("/overview")
  public ResponseEntity<HomeOverviewResponse> overview(
      @RequestParam(required = false) Boolean mine,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.overview(principal, Boolean.TRUE.equals(mine)));
  }

  @Operation(summary = "최근 연 항목 기록", description = "한 사람당 최근 50개만 남긴다.")
  @PostMapping("/recent")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void opened(
      @RequestBody JsonNode body, @AuthenticationPrincipal StaffPrincipal principal) {
    service.opened(principal, body);
  }
}
