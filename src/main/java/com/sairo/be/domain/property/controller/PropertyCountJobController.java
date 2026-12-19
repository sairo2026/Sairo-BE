package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyQueryService;
import com.sairo.be.global.countjob.CountJobKind;
import com.sairo.be.global.countjob.CountJobService;
import com.sairo.be.global.countjob.CountJobView;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@Tag(name = "COUNT_JOB", description = "정확한 건수 계산 작업")
public class PropertyCountJobController {

  public record PropertyCountJobRequest(@NotNull PropertyListRequest criteria) {}

  private final CountJobService jobs;
  private final PropertyQueryService properties;

  public PropertyCountJobController(CountJobService jobs, PropertyQueryService properties) {
    this.jobs = jobs;
    this.properties = properties;
  }

  @Operation(summary = "매물 정확 건수 계산 작업 접수", description = "고객 정확 건수 계산 작업 접수와 같은 규칙이다.")
  @PostMapping("/api/properties/count-jobs")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CountJobView> startProperties(
      @Valid @RequestBody PropertyCountJobRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    CountJobView view =
        jobs.start(
            principal,
            CountJobKind.PROPERTY,
            PropertyQueryService.countJobCondition(request.criteria()),
            (who, marker, timeout) ->
                properties.countForJob(who, request.criteria(), marker, timeout));
    return accepted(view);
  }

  @Operation(summary = "매물 정확 건수 계산 작업 조회")
  @GetMapping("/api/properties/count-jobs/{jobId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CountJobView> getProperties(
      @PathVariable String jobId, @AuthenticationPrincipal StaffPrincipal principal) {
    return noStore(jobs.get(principal, CountJobKind.PROPERTY, jobId));
  }

  @Operation(summary = "매물 정확 건수 계산 작업 취소", description = "끝난 작업이나 이미 만료된 작업도 204로 응답한다.")
  @DeleteMapping("/api/properties/count-jobs/{jobId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<Void> cancelProperties(
      @PathVariable String jobId, @AuthenticationPrincipal StaffPrincipal principal) {
    jobs.cancel(principal, CountJobKind.PROPERTY, jobId);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  private static ResponseEntity<CountJobView> accepted(CountJobView view) {
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .cacheControl(CacheControl.noStore())
        .body(view);
  }

  private static ResponseEntity<CountJobView> noStore(CountJobView view) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
  }
}
