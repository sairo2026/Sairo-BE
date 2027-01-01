package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.CustomerAssistantViewResponse;
import com.sairo.be.domain.customer.dto.response.CustomerCreateResponse;
import com.sairo.be.domain.customer.dto.response.CustomerDetailResponse;
import com.sairo.be.domain.customer.dto.response.CustomerListItemResponse;
import com.sairo.be.domain.customer.dto.response.CustomerListSliceResponse;
import com.sairo.be.domain.customer.dto.response.DuplicateCustomerCheckResponse;
import com.sairo.be.domain.customer.service.CustomerCommandService;
import com.sairo.be.domain.customer.service.CustomerCountService;
import com.sairo.be.domain.customer.service.CustomerQueryService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.CappedPageResponse;
import com.sairo.be.global.support.DeletionOutcome;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;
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
  private final CustomerCountService countService;

  public CustomerController(
      CustomerQueryService queryService,
      CustomerCommandService commandService,
      CustomerCountService countService) {
    this.queryService = queryService;
    this.commandService = commandService;
    this.countService = countService;
  }

  @Operation(
      summary = "고객 목록",
      description =
          "병합된 고객은 제외하고 병합 이력의 원래 이름·연락처도 검색한다. sort(updatedAt, name, createdAt 뒤에 ,asc 또는 ,desc)로"
              + " 정렬한다.")
  @GetMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CappedPageResponse<CustomerListItemResponse> list(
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
  public ResponseEntity<CappedPageResponse<CustomerListItemResponse>> search(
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

  public record CustomerCountResponse(
      @Schema(description = "일치 건수. capped이면 limit과 같고 실제 일치 건수는 이보다 많다.") long totalElements,
      @Schema(description = "일치 건수가 cappedAt을 넘었는지 여부") boolean capped,
      @Schema(description = "건수를 센 상한. limit을 보냈으면 limit, 없으면 10,000") int cappedAt,
      @Schema(description = "이 건수를 센 시각") OffsetDateTime countedAt) {}

  @Schema(name = "CustomerSliceRequest")
  public record SliceRequest(
      @NotNull SearchCriteria criteria,
      Integer page,
      Integer size,
      @Schema(description = "이전 응답의 nextCursor나 prevCursor. 보내면 page를 보낼 수 없다") String cursor,
      @Schema(description = "LAST이면 정렬의 끝에서 size건을 돌려준다. cursor·page와 함께 보낼 수 없다") String edge) {}

  @Operation(
      summary = "요청 본문을 사용한 고객 목록과 다음 페이지 유무 조회",
      description = "page 대신 cursor로 앞뒤 쪽을 이어 읽거나 edge=LAST로 끝 쪽을 읽을 수 있다. cursor가 올바르지 않으면 400이다.")
  @PostMapping("/slice")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CustomerListSliceResponse> searchSlice(
      @Valid @RequestBody SliceRequest request, @AuthenticationPrincipal StaffPrincipal principal) {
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
                PageQuery.of(request.page(), request.size()),
                request.cursor(),
                request.edge(),
                request.page()));
  }

  public record CountCriteria(String keyword, String role, Boolean archived) {
    @Override
    public String toString() {
      return "CountCriteria[redacted]";
    }
  }

  public record CountRequest(
      @NotNull CountCriteria criteria,
      @Schema(description = "검색·필터 결과를 이 수까지만 센다. 없으면 10,000까지만 센다.")
          @Min(1) @Max(BoundedCount.MAX_LIMIT) Integer limit) {}

  @Operation(
      summary = "요청 본문을 사용한 고객 목록 전체 건수 조회",
      description = "limit이 없으면 10,000까지만 센다. 일치 건수가 상한을 넘으면 totalElements는 상한과 같고 capped로 알린다.")
  @PostMapping("/count")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CustomerCountResponse> searchCount(
      @Valid @RequestBody CountRequest request, @AuthenticationPrincipal StaffPrincipal principal) {
    CountCriteria criteria = request.criteria();
    BoundedCount count =
        countService.count(
            principal,
            new CustomerCountService.Criteria(
                criteria.keyword(), criteria.role(), criteria.archived()),
            request.limit());
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new CustomerCountResponse(
                count.total(),
                count.capped(),
                request.limit() == null ? BoundedCount.MAX_LIMIT : request.limit(),
                TimeRules.toDisplayOffset(count.countedAt())));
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

  @Operation(
      summary = "같은 이름·전화번호 고객 후보 조회",
      description =
          "page와 size를 모두 생략하면 후보를 전부 돌려준다. page 또는 size(25, 50, 100)를 보내면 고객 번호순으로 쪽을 나눠 돌려주고"
              + " page, size, totalElements, hasNext 필드가 더해진다. 하나만 보내면 나머지는 page 0, size 25다.",
      deprecated = true)
  @GetMapping("/duplicate-candidates")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public DuplicateCustomerCheckResponse duplicateCandidates(
      @RequestParam(required = false) String name,
      @RequestParam(required = false) String phone,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.duplicateCandidates(principal, name, phone, null, pageOrNull(page, size));
  }

  private static PageQuery pageOrNull(Integer page, Integer size) {
    return page == null && size == null ? null : PageQuery.of(page, size);
  }

  public record DuplicateCandidatesRequest(String name, String phone, Long excludeCustomerId) {
    @Override
    public String toString() {
      return "DuplicateCandidatesRequest[redacted]";
    }
  }

  @Operation(
      summary = "고객 중복 후보 조회",
      description =
          "이름과 전화번호를 본문으로 받아 같은 사무소에서 조회한다. excludeCustomerId를 보내면 그 고객은 결과에서 뺀다. 쿼리 page 또는"
              + " size(25, 50, 100)를 보내면 고객 번호순으로 쪽을 나눠 돌려주고 page, size, totalElements, hasNext 필드가 더해진다."
              + " 둘 다 생략하면 후보를 전부 돌려준다.")
  @PostMapping("/duplicate-candidates")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<DuplicateCustomerCheckResponse> duplicateCandidates(
      @RequestBody DuplicateCandidatesRequest request,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            queryService.duplicateCandidates(
                principal,
                request.name(),
                request.phone(),
                request.excludeCustomerId(),
                pageOrNull(page, size)));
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

  @Operation(
      summary = "고객 삭제 또는 보관",
      description =
          "참조가 없으면 물리 삭제하고 있으면 보관한다. If-Match는 보내면 검사한다. "
              + "expectedEffect에 삭제 안내의 effect(DELETE 또는 ARCHIVE)를 보내면 버전이 맞을 때만 지금의 결과와 비교한다. DELETE와"
              + " ARCHIVE가 서로 바뀌었으면 아무것도 바꾸지 않고 409(VERSION_CONFLICT)와 currentEffect를 돌려준다."
              + " 버전이 다르면 결과를 비교하지 않고 409(VERSION_CONFLICT)와 currentVersion만 돌려준다."
              + " 다른 고객으로 합쳐져 삭제도 보관도 할 수 없는 상태면 currentEffect 없이 기존 오류를 돌려준다.")
  @DeleteMapping("/{customerId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      @PathVariable Long customerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestParam(required = false) DeletionOutcome expectedEffect,
      @AuthenticationPrincipal StaffPrincipal principal) {
    commandService.delete(
        principal,
        customerId,
        ifMatch == null ? null : IfMatchVersion.parse(ifMatch),
        expectedEffect);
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
