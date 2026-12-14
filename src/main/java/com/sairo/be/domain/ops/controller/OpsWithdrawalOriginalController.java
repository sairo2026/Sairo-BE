package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.billing.dto.WithdrawalOriginals.HoldReason;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Original;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.RetentionClass;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Schedule;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Source;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService.OriginalContent;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService.Registration;
import com.sairo.be.domain.ops.service.OpsBillingService;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/refund-requests/{refundId}/legal-withdrawal/originals")
@RequiresAccess(AccessPermission.OPERATOR)
@RequiresOperatorRole(OperatorRole.BILLING)
@Tag(name = "OPS")
public class OpsWithdrawalOriginalController {
  private final OpsBillingService service;

  public OpsWithdrawalOriginalController(OpsBillingService service) {
    this.service = service;
  }

  public record AttachRequest(
      @NotNull Source source,
      Instant occurredAt,
      @Size(max = 4096) String sourceExtract,
      @NotNull RetentionClass retentionClass,
      UUID retentionScheduleId,
      Instant documentedBasisUntil,
      boolean minimizationConfirmed) {}

  public record ConfirmRequest(
      @Positive long determinationId,
      @NotNull @Size(min = 2, max = 3) List<@NotNull @Pattern(regexp = "[0-9a-f]{64}") String> digests) {}

  public record HoldRequest(@NotNull HoldReason reason, @NotNull Instant until) {}

  public record HoldReleaseRequest(@AssertTrue boolean documentedNeedEnded) {}

  @Operation(summary = "Attach the minimized original to the assigned legal withdrawal")
  @PostMapping
  public ResponseEntity<Original> attach(
      @PathVariable long refundId,
      @Valid @RequestBody AttachRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            service.attachWithdrawalOriginal(
                principal.operatorId(),
                refundId,
                new Registration(
                    body.source(),
                    body.occurredAt(),
                    body.sourceExtract(),
                    body.retentionClass(),
                    body.retentionScheduleId(),
                    body.documentedBasisUntil(),
                    body.minimizationConfirmed()),
                session));
  }

  @Operation(summary = "Read active original metadata for one legal withdrawal")
  @GetMapping
  public ResponseEntity<PageResponse<Original>> list(
      @PathVariable long refundId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            service.withdrawalOriginals(
                principal.operatorId(), refundId, PageQuery.of(page, size), session));
  }

  @Operation(summary = "Read approved retention schedules for one legal withdrawal case")
  @GetMapping("/retention-schedules")
  public ResponseEntity<List<Schedule>> retentionSchedules(
      @PathVariable long refundId,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.withdrawalRetentionSchedules(principal.operatorId(), refundId, session));
  }

  @Operation(summary = "Open one case-scoped original after operator reauthentication")
  @GetMapping("/{originalId}")
  public ResponseEntity<OriginalContent> original(
      @PathVariable long refundId,
      @PathVariable UUID originalId,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.withdrawalOriginal(principal.operatorId(), refundId, originalId, session));
  }

  @Operation(summary = "Confirm independent review of the exact receipt, decision and calendar")
  @PostMapping("/review")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public ResponseEntity<Void> review(
      @PathVariable long refundId,
      @Valid @RequestBody ConfirmRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    service.reviewWithdrawalOriginals(
        principal.operatorId(), refundId, body.determinationId(), body.digests(), session);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @Operation(summary = "Revoke an original from use while the case awaits review")
  @PostMapping("/{originalId}/revoke")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public ResponseEntity<Void> revoke(
      @PathVariable long refundId,
      @PathVariable UUID originalId,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    service.revokeWithdrawalOriginal(principal.operatorId(), refundId, originalId, session);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @Operation(summary = "Record an expiring legal or regulatory evidence hold")
  @PostMapping("/{originalId}/hold")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public ResponseEntity<Void> hold(
      @PathVariable long refundId,
      @PathVariable UUID originalId,
      @Valid @RequestBody HoldRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    service.holdWithdrawalOriginal(
        principal.operatorId(), refundId, originalId, body.reason(), body.until(), session);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @Operation(summary = "보전 필요가 끝난 청약철회 원본의 보류를 해제한다")
  @PostMapping("/{originalId}/hold/release")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public ResponseEntity<Void> releaseHold(
      @PathVariable long refundId,
      @PathVariable UUID originalId,
      @Valid @RequestBody HoldReleaseRequest body,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    service.releaseWithdrawalOriginalHold(principal.operatorId(), refundId, originalId, session);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }
}
