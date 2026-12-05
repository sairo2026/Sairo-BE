package com.sairo.be.domain.billing.controller;

import com.sairo.be.domain.billing.service.FlatRateQuoteService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.AcceptRequest;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.Quote;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.QuoteRequest;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.Operation;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RequiresAccess(AccessPermission.OWNER)
@RestController
@RequestMapping("/api/subscriptions/flat-rate-quotes")
public class FlatRateQuoteController {

  private final FlatRateQuoteService quotes;

  public FlatRateQuoteController(FlatRateQuoteService quotes) {
    this.quotes = quotes;
  }

  @Operation(summary = "승인된 정액제 버전의 대표 전용 견적 생성")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public ResponseEntity<Quote> create(
      @AuthenticationPrincipal StaffPrincipal owner,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody QuoteRequest request) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(quotes.create(owner, request, idempotencyKey));
  }

  @Operation(summary = "동일 가격 및 약관의 견적 수락 기록", description = "이 요청에서 구독이나 실제 결제를 시작하지 않는다.")
  @PostMapping("/{quoteId}/accept")
  public ResponseEntity<Quote> accept(
      @AuthenticationPrincipal StaffPrincipal owner,
      @PathVariable UUID quoteId,
      @RequestBody AcceptRequest request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(quotes.accept(owner, quoteId, request));
  }
}
