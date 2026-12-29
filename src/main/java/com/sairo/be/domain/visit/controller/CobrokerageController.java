package com.sairo.be.domain.visit.controller;

import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.CobrokerageEventsResponse;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.CobrokerageOfferItem;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.CobrokerageOfferPage;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.ReceivedCobrokerageOffer;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.ReceivedCobrokeragePage;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.SharedPropertyResponse;
import com.sairo.be.domain.visit.service.CobrokerageService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "VISIT", description = "다른 사무소와 공동중개 제안·수락")
public class CobrokerageController {

  private static final String OFFERS =
      "/api/properties/{propertyId}/access-approvals/{approvalId}/cobrokerage-offers";
  private static final String RECEIVED = "/api/cobrokerage-offers";

  private final CobrokerageService service;

  public CobrokerageController(CobrokerageService service) {
    this.service = service;
  }

  @Operation(
      summary = "공동중개 제안",
      description = "다른 사무소가 수락해야 신청 허용이 생긴다. 공유 항목은 PRICE와 ADDRESS_DETAIL이다.")
  @PostMapping(OFFERS)
  @ResponseStatus(HttpStatus.CREATED)
  public CobrokerageOfferItem offer(
      @PathVariable Long propertyId,
      @PathVariable Long approvalId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.offer(principal, propertyId, approvalId, idempotencyKey, body);
  }

  @Operation(summary = "보낸 공동중개 제안 목록", description = "최신 제안이 앞이다.")
  @GetMapping(OFFERS)
  public CobrokerageOfferPage offers(
      @PathVariable Long propertyId,
      @PathVariable Long approvalId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.offers(principal, propertyId, approvalId, PageQuery.of(page, size));
  }

  @Operation(summary = "공동중개 제안 취소", description = "답을 기다리는 제안만 취소한다.")
  @PostMapping(OFFERS + "/{offerId}/cancel")
  public CobrokerageOfferItem cancel(
      @PathVariable Long propertyId,
      @PathVariable Long approvalId,
      @PathVariable Long offerId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.cancel(principal, propertyId, approvalId, offerId);
  }

  @Operation(summary = "공동중개 제안 이력")
  @GetMapping(OFFERS + "/{offerId}/events")
  public CobrokerageEventsResponse events(
      @PathVariable Long propertyId,
      @PathVariable Long approvalId,
      @PathVariable Long offerId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.events(principal, propertyId, approvalId, offerId);
  }

  @Operation(summary = "받은 공동중개 제안 목록", description = "수락 전에는 시·도와 시·군·구까지만 보인다.")
  @GetMapping(RECEIVED + "/received")
  public ReceivedCobrokeragePage received(
      @RequestParam(required = false) String state,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.received(principal, state, PageQuery.of(page, size));
  }

  @Operation(
      summary = "공동중개 제안 수락",
      description = "사무소 전체 제안은 대표만, 중개사 지정 제안은 그 중개사만 답한다. 수락하면 신청 허용이 생긴다.")
  @PostMapping(RECEIVED + "/{offerId}/accept")
  public ReceivedCobrokerageOffer accept(
      @PathVariable Long offerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.accept(principal, offerId);
  }

  @Operation(summary = "공동중개 제안 거절")
  @PostMapping(RECEIVED + "/{offerId}/decline")
  public ReceivedCobrokerageOffer decline(
      @PathVariable Long offerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.decline(principal, offerId);
  }

  @Operation(summary = "수락한 공동중개 끝내기", description = "이 허용으로 낸 대기 신청은 기간 만료로 끝나고 확정 방문은 유지한다.")
  @PostMapping(RECEIVED + "/{offerId}/withdraw")
  public ReceivedCobrokerageOffer withdraw(
      @PathVariable Long offerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.withdraw(principal, offerId);
  }

  @Operation(
      summary = "공동중개로 공유받은 매물",
      description = "수락한 유효한 협업만 본다. 공유 항목에 없는 값은 null이며 고객·소유자 정보는 없다.")
  @GetMapping(RECEIVED + "/{offerId}/shared-property")
  public SharedPropertyResponse sharedProperty(
      @PathVariable Long offerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.sharedProperty(principal, offerId);
  }
}
