package com.sairo.be.domain.home.controller;

import com.sairo.be.domain.home.dto.response.NotificationItem;
import com.sairo.be.domain.home.dto.response.NotificationOpenResponse;
import com.sairo.be.domain.home.service.NotificationService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/me/notifications")
@RequiresAccess(AccessPermission.AUTHENTICATED)
@Tag(name = "HOME", description = "알림함")
public class AccountNotificationController {

  private final NotificationService notificationService;

  public AccountNotificationController(NotificationService notificationService) {
    this.notificationService = notificationService;
  }

  @Operation(
      summary = "계정 알림 목록",
      description = "사무소에 속하지 않은 본인 계정 알림만 최근 발생순으로 돌려준다. 승인된 사무소가 없어도 조회할 수 있다.")
  @GetMapping
  public PageResponse<NotificationItem> list(
      @RequestParam(required = false, defaultValue = "false") boolean unreadOnly,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return notificationService.listAccount(
        principal.userId(), unreadOnly, PageQuery.of(page, size));
  }

  @Operation(summary = "계정 알림 읽음 처리", description = "이미 읽은 알림도 같은 결과로 처리한다.")
  @PostMapping("/{notificationId}/read")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void read(
      @PathVariable Long notificationId, @AuthenticationPrincipal StaffPrincipal principal) {
    notificationService.markAccountRead(principal.userId(), notificationId);
  }

  @Operation(
      summary = "알림 열기",
      description =
          "본인 알림을 읽음으로 바꾸고 지금 열 수 있는 화면을 돌려준다. 사무소 알림도 열 수 있다. 권한이 없거나 대상이 없으면 available이 false다."
              + " 없거나 거둬들였거나 다른 사람의 알림이면 모두 404다.")
  @PostMapping("/{notificationId}/open")
  public NotificationOpenResponse open(
      @PathVariable Long notificationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return notificationService.open(principal.userId(), notificationId);
  }
}
