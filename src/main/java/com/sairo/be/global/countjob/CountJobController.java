package com.sairo.be.global.countjob;

import com.sairo.be.domain.customer.controller.CustomerController.CountCriteria;
import com.sairo.be.domain.customer.service.CustomerQueryService;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyQueryService;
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
public class CountJobController {

  public record CustomerCountJobRequest(@NotNull CountCriteria criteria) {}

  public record PropertyCountJobRequest(@NotNull PropertyListRequest criteria) {}

  private final CountJobService jobs;
  private final CustomerQueryService customers;
  private final PropertyQueryService properties;

  public CountJobController(
      CountJobService jobs, CustomerQueryService customers, PropertyQueryService properties) {
    this.jobs = jobs;
    this.customers = customers;
    this.properties = properties;
  }

  @Operation(
      summary = "고객 정확 건수 계산 작업 접수",
      description =
          "일치 건수를 상한 없이 정확히 세는 작업을 시작한다. 같은 조건의 작업이 진행 중이거나 최근 30초 안에 끝났으면"
              + " 그 작업을 deduplicated=true로 돌려주며 끝난 결과면 status가 바로 SUCCEEDED이다. 다른 조건의 작업이 진행 중이거나 서버가 바쁘면 Retry-After와 함께 429로 응답한다.")
  @PostMapping("/api/customers/count-jobs")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CountJobView> startCustomers(
      @Valid @RequestBody CustomerCountJobRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    var filter =
        CustomerQueryService.countFilter(
            request.criteria().keyword(), request.criteria().role(), request.criteria().archived());
    CountJobView view =
        jobs.start(
            principal,
            CountJobKind.CUSTOMER,
            filter.keyword() + "|" + filter.role() + "|" + filter.archived(),
            (who, marker, timeout) ->
                customers.countForJob(
                    who,
                    request.criteria().keyword(),
                    request.criteria().role(),
                    request.criteria().archived(),
                    marker,
                    timeout));
    return accepted(view);
  }

  @Operation(summary = "고객 정확 건수 계산 작업 조회")
  @GetMapping("/api/customers/count-jobs/{jobId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CountJobView> getCustomers(
      @PathVariable String jobId, @AuthenticationPrincipal StaffPrincipal principal) {
    return noStore(jobs.get(principal, CountJobKind.CUSTOMER, jobId));
  }

  @Operation(summary = "고객 정확 건수 계산 작업 취소", description = "끝난 작업이나 이미 만료된 작업도 204로 응답한다.")
  @DeleteMapping("/api/customers/count-jobs/{jobId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<Void> cancelCustomers(
      @PathVariable String jobId, @AuthenticationPrincipal StaffPrincipal principal) {
    jobs.cancel(principal, CountJobKind.CUSTOMER, jobId);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }

  @Operation(summary = "매물 정확 건수 계산 작업 접수", description = "고객 정확 건수 계산 작업 접수와 같은 규칙이다.")
  @PostMapping("/api/properties/count-jobs")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CountJobView> startProperties(
      @Valid @RequestBody PropertyCountJobRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    var filter = PropertyQueryService.toFilter(request.criteria());
    CountJobView view =
        jobs.start(
            principal,
            CountJobKind.PROPERTY,
            String.valueOf(filter.withoutSort()),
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
