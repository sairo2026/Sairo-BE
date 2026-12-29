package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.request.AdRequests.AdConfirmRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdInflowRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdPostedRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdReconfirmRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdWithdrawRequest;
import com.sairo.be.domain.property.dto.response.AdResponses.AdExportView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdInflowListView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdInflowView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPostingDetailView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPostingListView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPostingView;
import com.sairo.be.domain.property.service.AdPostingService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ad-postings")
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "PROPERTY_AD")
public class AdPostingController {

  private final AdPostingService service;

  public AdPostingController(AdPostingService service) {
    this.service = service;
  }

  @Operation(summary = "게시할 광고 확인", description = "매물 담당자만 할 수 있다. 외부에 올리지 않고 내보낼 수 있는 상태로 둔다.")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public AdPostingView confirm(
      @Valid @RequestBody AdConfirmRequest request,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.confirm(principal, request, idempotencyKey);
  }

  @Operation(summary = "광고 기록 목록", description = "최신순으로 cursor를 써서 넘긴다.")
  @GetMapping
  public AdPostingListView list(
      @RequestParam(required = false) Long propertyId,
      @RequestParam(required = false) Long channelId,
      @RequestParam(required = false) String state,
      @RequestParam(required = false) String attention,
      @RequestParam(required = false) Long cursor,
      @RequestParam(defaultValue = "20") @Min(1) @Max(50) int size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, propertyId, channelId, state, attention, cursor, size);
  }

  @Operation(summary = "광고 기록 상세")
  @GetMapping("/{postingId}")
  public AdPostingDetailView detail(
      @PathVariable Long postingId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.detail(principal, postingId);
  }

  @Operation(summary = "바뀐 내용 다시 확인", description = "매물 담당자만 할 수 있다.")
  @PostMapping("/{postingId}/reconfirm")
  public AdPostingView reconfirm(
      @PathVariable Long postingId,
      @Valid @RequestBody AdReconfirmRequest request,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.reconfirm(principal, postingId, request, ifMatch);
  }

  @Operation(summary = "광고 내보내기", description = "복사할 문구와 내려받을 파일 내용을 준다.")
  @PostMapping("/{postingId}/export")
  public AdExportView export(
      @PathVariable Long postingId,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.export(principal, postingId, ifMatch);
  }

  @Operation(summary = "외부에 게시한 결과 기록")
  @PostMapping("/{postingId}/posted")
  public AdPostingView posted(
      @PathVariable Long postingId,
      @Valid @RequestBody AdPostedRequest request,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.recordPosted(principal, postingId, request, ifMatch);
  }

  @Operation(summary = "외부에서 내린 결과 기록")
  @PostMapping("/{postingId}/withdrawn")
  public AdPostingView withdrawn(
      @PathVariable Long postingId,
      @Valid @RequestBody AdWithdrawRequest request,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.recordWithdrawn(principal, postingId, request, ifMatch);
  }

  @Operation(summary = "게시하지 않은 광고 취소")
  @PostMapping("/{postingId}/cancel")
  public AdPostingView cancel(
      @PathVariable Long postingId,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.cancel(principal, postingId, ifMatch);
  }

  @Operation(summary = "광고로 들어온 문의 기록")
  @PostMapping("/{postingId}/inflows")
  @ResponseStatus(HttpStatus.CREATED)
  public AdInflowView addInflow(
      @PathVariable Long postingId,
      @Valid @RequestBody AdInflowRequest request,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.addInflow(principal, postingId, request, idempotencyKey);
  }

  @Operation(summary = "광고로 들어온 문의 목록")
  @GetMapping("/{postingId}/inflows")
  public AdInflowListView inflows(
      @PathVariable Long postingId,
      @RequestParam(required = false) Long cursor,
      @RequestParam(defaultValue = "20") @Min(1) @Max(50) int size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.inflows(principal, postingId, cursor, size);
  }

  @Operation(summary = "광고로 들어온 문의 기록 삭제", description = "기록한 사람이나 대표만 할 수 있다.")
  @DeleteMapping("/{postingId}/inflows/{inflowId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteInflow(
      @PathVariable Long postingId,
      @PathVariable Long inflowId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    service.deleteInflow(principal, postingId, inflowId);
  }
}
