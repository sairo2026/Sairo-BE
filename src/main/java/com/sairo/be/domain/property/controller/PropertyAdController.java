package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.request.AdRequests.AdProfileRequest;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPreviewView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdProfileEnvelope;
import com.sairo.be.domain.property.service.AdPostingService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/properties/{propertyId}")
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "PROPERTY_AD")
public class PropertyAdController {

  private final AdPostingService service;

  public PropertyAdController(AdPostingService service) {
    this.service = service;
  }

  @Operation(summary = "매물 광고 정보 조회")
  @GetMapping("/ad-profile")
  public AdProfileEnvelope profile(
      @PathVariable Long propertyId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.profile(principal, propertyId);
  }

  @Operation(summary = "매물 광고 정보 저장", description = "동·호, 연락처, 소유자·점유자 이름, 상세주소, 메모 내용은 받지 않는다.")
  @PutMapping("/ad-profile")
  public AdProfileEnvelope saveProfile(
      @PathVariable Long propertyId,
      @Valid @RequestBody AdProfileRequest request,
      @RequestHeader(name = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.saveProfile(principal, propertyId, request, ifMatch);
  }

  @Operation(summary = "광고 미리보기", description = "빠진 법정 표시 항목과 게시 전에 확인할 안내를 함께 준다.")
  @GetMapping("/ad-preview")
  public AdPreviewView preview(
      @PathVariable Long propertyId,
      @RequestParam String dealType,
      @RequestParam(required = false) Long channelId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.preview(principal, propertyId, dealType, channelId);
  }
}
