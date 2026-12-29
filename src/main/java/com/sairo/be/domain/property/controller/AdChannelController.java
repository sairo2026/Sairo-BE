package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.request.AdRequests.AdChannelCreateRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdChannelUpdateRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdContactUpdateRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdMonthlyCountRequest;
import com.sairo.be.domain.property.dto.response.AdResponses.AdChannelListView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdChannelView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdContactView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdReconciliationItemView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdReconciliationView;
import com.sairo.be.domain.property.service.AdChannelService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ad-channels")
@Tag(name = "PROPERTY_AD", description = "외부 광고 채널, 광고 문구, 게시 기록, 유입 대사")
public class AdChannelController {

  private final AdChannelService service;

  public AdChannelController(AdChannelService service) {
    this.service = service;
  }

  @Operation(summary = "광고 채널 목록", description = "기능이 꺼져 있으면 enabled=false와 빈 목록을 준다.")
  @GetMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public AdChannelListView list(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal);
  }

  @Operation(summary = "광고에 표시할 사무소 전화 저장", description = "등록관청에 신고한 전화를 대표가 적는다.")
  @PutMapping("/contact")
  @RequiresAccess(AccessPermission.OWNER)
  public AdContactView updateContact(
      @Valid @RequestBody AdContactUpdateRequest request,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.updateContact(principal, request, ifMatch);
  }

  @Operation(summary = "광고 채널 추가")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresAccess(AccessPermission.OWNER)
  public AdChannelView create(
      @Valid @RequestBody AdChannelCreateRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.create(principal, request);
  }

  @Operation(summary = "광고 채널 수정")
  @PatchMapping("/{channelId}")
  @RequiresAccess(AccessPermission.OWNER)
  public AdChannelView update(
      @PathVariable Long channelId,
      @Valid @RequestBody AdChannelUpdateRequest request,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.update(principal, channelId, request, ifMatch);
  }

  @Operation(summary = "채널 화면에 나온 월별 문의 수 저장")
  @PutMapping("/{channelId}/monthly-counts/{month}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public AdReconciliationItemView updateMonth(
      @PathVariable Long channelId,
      @PathVariable String month,
      @Valid @RequestBody AdMonthlyCountRequest request,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.updateMonth(principal, channelId, month, request.reportedCount(), ifMatch);
  }

  @Operation(summary = "월별 유입 대사", description = "채널이 알려 준 문의 수와 직접 기록한 유입 수를 견준다.")
  @GetMapping("/reconciliation")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public AdReconciliationView reconciliation(
      @RequestParam String month, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.reconciliation(principal, month);
  }
}
