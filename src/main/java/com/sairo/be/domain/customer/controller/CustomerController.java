package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.CustomerAssistantViewResponse;
import com.sairo.be.domain.customer.dto.response.CustomerCreateResponse;
import com.sairo.be.domain.customer.dto.response.CustomerDetailResponse;
import com.sairo.be.domain.customer.dto.response.CustomerListItemResponse;
import com.sairo.be.domain.customer.dto.response.CustomerListSliceResponse;
import com.sairo.be.domain.customer.dto.response.DuplicateCustomerCheckResponse;
import com.sairo.be.domain.customer.service.CustomerCommandService;
import com.sairo.be.domain.customer.service.CustomerQueryService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/customers")
@Tag(name = "CUSTOMER", description = "고객 등록·조회·수정·보관")
public class CustomerController {

  private final CustomerQueryService queryService;
  private final CustomerCommandService commandService;

  public CustomerController(
      CustomerQueryService queryService, CustomerCommandService commandService) {
    this.queryService = queryService;
    this.commandService = commandService;
  }

  @Operation(
      summary = "고객 목록",
      description =
          "병합된 고객은 제외하고 병합 이력의 원래 이름·연락처도 검색한다. sort(updatedAt, name, createdAt 뒤에 ,asc 또는 ,desc)로"
              + " 정렬한다.")
  @GetMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public PageResponse<CustomerListItemResponse> list(
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) String role,
      @RequestParam(required = false) Boolean archived,
      @RequestParam(required = false) String sort,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.list(principal, keyword, role, archived, sort, PageQuery.of(page, size));
  }

  public record SearchCriteria(String keyword, String role, Boolean archived, String sort) {
    @Override
    public String toString() {
      return "SearchCriteria[redacted]";
    }
  }

  @Schema(name = "CustomerPrivateSearchRequest")
  public record SearchRequest(@NotNull SearchCriteria criteria, Integer page, Integer size) {}

  @Operation(summary = "고객 목록 검색", description = "기존 목록과 같은 필터와 정렬을 요청 본문으로 받는다.")
  @PostMapping("/search")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<PageResponse<CustomerListItemResponse>> search(
      @Valid @RequestBody SearchRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    SearchCriteria criteria = request.criteria();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            queryService.list(
                principal,
                criteria.keyword(),
                criteria.role(),
                criteria.archived(),
                criteria.sort(),
                PageQuery.of(request.page(), request.size())));
  }

  @Operation(summary = "고객 목록과 다음 페이지 유무 조회")
  @GetMapping("/slice")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CustomerListSliceResponse slice(
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) String role,
      @RequestParam(required = false) Boolean archived,
      @RequestParam(required = false) String sort,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.slice(principal, keyword, role, archived, sort, PageQuery.of(page, size));
  }

  @Operation(summary = "고객 검색의 정확한 전체 건수 조회")
  @GetMapping("/count")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CustomerCountResponse count(
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) String role,
      @RequestParam(required = false) Boolean archived,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return new CustomerCountResponse(queryService.count(principal, keyword, role, archived));
  }

  public record CustomerCountResponse(long totalElements) {}

  @Operation(summary = "요청 본문을 사용한 고객 목록과 다음 페이지 유무 조회")
  @PostMapping("/slice")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CustomerListSliceResponse> searchSlice(
      @Valid @RequestBody SearchRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    SearchCriteria criteria = request.criteria();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            queryService.slice(
                principal,
                criteria.keyword(),
                criteria.role(),
                criteria.archived(),
                criteria.sort(),
                PageQuery.of(request.page(), request.size())));
  }

  public record CountCriteria(String keyword, String role, Boolean archived) {
    @Override
    public String toString() {
      return "CountCriteria[redacted]";
    }
  }

  public record CountRequest(@NotNull CountCriteria criteria) {}

  @Operation(summary = "요청 본문을 사용한 고객 목록 전체 건수 조회")
  @PostMapping("/count")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CustomerCountResponse> searchCount(
      @Valid @RequestBody CountRequest request, @AuthenticationPrincipal StaffPrincipal principal) {
    CountCriteria criteria = request.criteria();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new CustomerCountResponse(
                queryService.count(
                    principal, criteria.keyword(), criteria.role(), criteria.archived())));
  }

  @Operation(
      summary = "고객 등록",
      description =
          "수집 근거·목적·보유기한이 필수이며 같은 이름·번호가 있어도 자동 병합하지 않는다."
              + " Idempotency-Key 헤더를 보내면 같은 키의 재요청은 새로 만들지 않고 첫 응답을 돌려준다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @ResponseStatus(HttpStatus.CREATED)
  public CustomerCreateResponse create(
      @RequestBody JsonNode body,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return commandService.create(principal, body, idempotencyKey);
  }

  @Operation(summary = "같은 이름·전화번호 고객 후보 조회", deprecated = true)
  @GetMapping("/duplicate-candidates")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public DuplicateCustomerCheckResponse duplicateCandidates(
      @RequestParam(required = false) String name,
      @RequestParam(required = false) String phone,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.duplicateCandidates(principal, name, phone);
  }

  public record DuplicateCandidatesRequest(String name, String phone) {
    @Override
    public String toString() {
      return "DuplicateCandidatesRequest[redacted]";
    }
  }

  @Operation(summary = "고객 중복 후보 조회", description = "이름과 전화번호를 본문으로 받아 같은 사무소에서 조회한다.")
  @PostMapping("/duplicate-candidates")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<DuplicateCustomerCheckResponse> duplicateCandidates(
      @RequestBody DuplicateCandidatesRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(queryService.duplicateCandidates(principal, request.name(), request.phone()));
  }

  @Operation(
      summary = "고객 상세",
      description = "병합된 고객은 200으로 status=MERGED와 mergedIntoCustomerId를 돌려준다.")
  @GetMapping("/{customerId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CustomerDetailResponse detail(
      @PathVariable Long customerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.detail(principal, customerId);
  }

  @Operation(summary = "고객 기본정보 수정", description = "If-Match에 현재 고객 version을 보낸다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PatchMapping("/{customerId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CustomerDetailResponse update(
      @PathVariable Long customerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return commandService.update(principal, customerId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(summary = "고객 삭제 또는 보관", description = "참조가 없으면 물리 삭제하고 있으면 보관한다. If-Match는 보내면 검사한다.")
  @DeleteMapping("/{customerId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      @PathVariable Long customerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    commandService.delete(
        principal, customerId, ifMatch == null ? null : IfMatchVersion.parse(ifMatch));
  }

  @Operation(summary = "보관 고객 복원", description = "If-Match는 보내면 검사한다.")
  @PostMapping("/{customerId}/restore")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CustomerDetailResponse restore(
      @PathVariable Long customerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return commandService.restore(
        principal, customerId, ifMatch == null ? null : IfMatchVersion.parse(ifMatch));
  }

  @Operation(summary = "현장안내 보조 조회", description = "이름과 연락처만 돌려준다.")
  @GetMapping("/{customerId}/assistant-view")
  @RequiresAccess(AccessPermission.STAFF)
  public CustomerAssistantViewResponse assistantView(
      @PathVariable Long customerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.assistantView(principal, customerId);
  }
}
