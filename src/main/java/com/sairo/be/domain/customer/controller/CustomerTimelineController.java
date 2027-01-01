package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.CustomerTimelineResponse;
import com.sairo.be.domain.customer.service.CustomerTimelineService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "CUSTOMER", description = "고객 타임라인")
public class CustomerTimelineController {

  private final CustomerTimelineService service;

  public CustomerTimelineController(CustomerTimelineService service) {
    this.service = service;
  }

  @Operation(
      summary = "고객 타임라인",
      description =
          "상담, 방문, 계약, 업무, 담당 변경, 병합을 새 것부터 돌려준다. types는 CONSULTATION, VISIT, CONTRACT, TASK,"
              + " ASSIGNMENT, CUSTOMER이고 생략하면 전부다. size는 25, 50, 100이다.")
  @GetMapping("/api/customers/{customerId}/timeline")
  public ResponseEntity<CustomerTimelineResponse> timeline(
      @PathVariable Long customerId,
      @RequestParam(required = false) List<String> types,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            service.timeline(
                principal, customerId, types, cursor, PageQuery.of(null, size).size()));
  }
}
