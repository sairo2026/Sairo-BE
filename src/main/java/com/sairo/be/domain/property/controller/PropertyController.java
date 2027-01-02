package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.dto.request.PropertyCoverPhotoRequest;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.dto.response.PropertyCreateResponse;
import com.sairo.be.domain.property.dto.response.PropertyDetailResponse;
import com.sairo.be.domain.property.dto.response.PropertyDuplicateCheckResponse;
import com.sairo.be.domain.property.dto.response.PropertyFieldValueResponse;
import com.sairo.be.domain.property.dto.response.PropertyListItemResponse;
import com.sairo.be.domain.property.dto.response.PropertyListSliceResponse;
import com.sairo.be.domain.property.dto.response.PropertyPhotoOrderResponse;
import com.sairo.be.domain.property.dto.response.PropertyPhotoResponse;
import com.sairo.be.domain.property.dto.response.PropertyUpdateResponse;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.domain.property.service.PropertyCountService;
import com.sairo.be.domain.property.service.PropertyFieldValueService;
import com.sairo.be.domain.property.service.PropertyPhotoService;
import com.sairo.be.domain.property.service.PropertyPhotoThumbnailService;
import com.sairo.be.domain.property.service.PropertyQueryService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.CappedPageResponse;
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
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/properties")
@Tag(name = "PROPERTY", description = "매물 등록·조회·수정, 사진, 커스텀 필드 값")
public class PropertyController {

  private final PropertyQueryService queryService;
  private final PropertyCommandService commandService;
  private final PropertyPhotoService photoService;
  private final PropertyPhotoThumbnailService thumbnailService;
  private final PropertyFieldValueService fieldValueService;
  private final PropertyCountService countService;

  public PropertyController(
      PropertyQueryService queryService,
      PropertyCommandService commandService,
      PropertyPhotoService photoService,
      PropertyPhotoThumbnailService thumbnailService,
      PropertyFieldValueService fieldValueService,
      PropertyCountService countService) {
    this.queryService = queryService;
    this.commandService = commandService;
    this.photoService = photoService;
    this.thumbnailService = thumbnailService;
    this.fieldValueService = fieldValueService;
    this.countService = countService;
  }

  @Operation(
      summary = "매물 목록",
      description =
          "키워드, 카테고리, 거래유형, 가격·면적 범위, 담당자, 등록 단계, 보관 여부로 거른다. sort(updatedAt, name, createdAt 뒤에"
              + " ,asc 또는 ,desc)로 정렬한다. searchScope=VISIT는 같은 사무소의 미마감 활성 매물을 조회한다."
              + " searchScope=AVAILABLE에서는 활성 거래 제안과 region, moveInType, moveInBy를 사용할 수 있다."
              + " dealStatus(AVAILABLE, NEGOTIATING, COMPLETED, WITHDRAWN)로 거래 상태를 거른다.")
  @GetMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CappedPageResponse<PropertyListItemResponse> list(
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) Long categoryId,
      @RequestParam(required = false) String dealType,
      @RequestParam(required = false) Long priceMin,
      @RequestParam(required = false) Long priceMax,
      @RequestParam(required = false) String areaType,
      @RequestParam(required = false) BigDecimal areaMin,
      @RequestParam(required = false) BigDecimal areaMax,
      @RequestParam(required = false) Long managingMembershipId,
      @RequestParam(required = false) String registrationStage,
      @RequestParam(required = false) Boolean archived,
      @RequestParam(required = false) String sort,
      @RequestParam(required = false) String searchScope,
      @RequestParam(required = false) String region,
      @RequestParam(required = false) String moveInType,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
          LocalDate moveInBy,
      @RequestParam(required = false) String dealStatus,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.list(
        principal,
        new PropertyListRequest(
            keyword,
            categoryId,
            dealType,
            priceMin,
            priceMax,
            areaType,
            areaMin,
            areaMax,
            managingMembershipId,
            registrationStage,
            archived,
            sort,
            searchScope,
            region,
            moveInType,
            moveInBy,
            dealStatus),
        PageQuery.of(page, size));
  }

  @Schema(name = "PropertyPrivateSearchRequest")
  public record SearchRequest(@NotNull PropertyListRequest criteria, Integer page, Integer size) {}

  @Operation(summary = "매물 목록 검색", description = "기존 목록과 같은 필터와 정렬을 요청 본문으로 받는다.")
  @PostMapping("/search")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<CappedPageResponse<PropertyListItemResponse>> search(
      @Valid @RequestBody SearchRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            queryService.list(
                principal, request.criteria(), PageQuery.of(request.page(), request.size())));
  }

  @Schema(name = "PropertySliceRequest")
  public record SliceRequest(
      @NotNull PropertyListRequest criteria,
      Integer page,
      Integer size,
      @Schema(description = "이전 응답의 nextCursor나 prevCursor. 보내면 page를 보낼 수 없다") String cursor,
      @Schema(description = "LAST이면 정렬의 끝에서 size건을 돌려준다. cursor·page와 함께 보낼 수 없다") String edge) {}

  @Operation(
      summary = "매물 목록 일부",
      description =
          "본문 검색 조건으로 현재 쪽과 다음 쪽 여부를 조회한다. page 대신 cursor로 앞뒤 쪽을 이어 읽거나"
              + " edge=LAST로 끝 쪽을 읽을 수 있고 cursor가 올바르지 않으면 400이다.")
  @PostMapping("/slice")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<PropertyListSliceResponse> slice(
      @Valid @RequestBody SliceRequest request, @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            queryService.slice(
                principal,
                request.criteria(),
                PageQuery.of(request.page(), request.size()),
                request.cursor(),
                request.edge(),
                request.page()));
  }

  public record PropertyCountRequest(
      @NotNull PropertyListRequest criteria,
      @Schema(description = "검색·필터 결과를 이 수까지만 센다. 없으면 10,000까지만 센다. 검색어와 필터가 없으면 항상 정확하게 센다.")
          @Min(1) @Max(BoundedCount.MAX_LIMIT) Integer limit) {}

  public record PropertyCountResponse(
      @Schema(description = "일치 건수. capped이면 limit과 같고 실제 일치 건수는 이보다 많다.") long totalElements,
      @Schema(description = "일치 건수가 cappedAt을 넘었는지 여부") boolean capped,
      @Schema(description = "건수를 센 상한. limit을 보냈으면 limit, 없으면 10,000") int cappedAt,
      @Schema(description = "이 건수를 센 시각") OffsetDateTime countedAt) {}

  @Operation(
      summary = "매물 검색 전체 건수",
      description =
          "limit이 없으면 10,000까지만 센다. 일치 건수가 상한을 넘으면 totalElements는 상한과 같고 capped로 알린다."
              + " 검색어와 필터가 없으면 정확한 건수를 돌려준다.")
  @PostMapping("/count")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<PropertyCountResponse> count(
      @Valid @RequestBody PropertyCountRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    BoundedCount count = countService.count(principal, request.criteria(), request.limit());
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new PropertyCountResponse(
                count.total(),
                count.capped(),
                request.limit() == null ? BoundedCount.MAX_LIMIT : request.limit(),
                TimeRules.toDisplayOffset(count.countedAt())));
  }

  @Operation(
      summary = "매물 등록(임시저장)",
      description =
          "name과 categoryId만 있어도 DRAFT로 저장한다. Idempotency-Key 헤더를 보내면 같은 키의 재요청은"
              + " 새로 만들지 않고 첫 응답을 돌려준다.")
  @PostMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @ResponseStatus(HttpStatus.CREATED)
  public PropertyCreateResponse create(
      @RequestBody JsonNode body,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return commandService.create(principal, body, idempotencyKey);
  }

  @Operation(summary = "등록 전 유사 주소 매물 조회", deprecated = true)
  @GetMapping("/duplicate-check")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<PropertyDuplicateCheckResponse> duplicateCheck(
      @RequestParam String address,
      @RequestParam(required = false) String addressDetail,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return duplicateMatches(principal, address, addressDetail, null);
  }

  public record DuplicateCheckRequest(
      String address, String addressDetail, Long excludePropertyId) {}

  @Operation(
      summary = "등록 전 유사 주소 매물 조회",
      description = "주소를 본문으로 받아 같은 사무소의 매물만 조회한다. excludePropertyId를 보내면 그 매물은 결과에서 뺀다.")
  @PostMapping("/duplicate-check")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<PropertyDuplicateCheckResponse> duplicateCheck(
      @RequestBody DuplicateCheckRequest body, @AuthenticationPrincipal StaffPrincipal principal) {
    return duplicateMatches(
        principal, body.address(), body.addressDetail(), body.excludePropertyId());
  }

  private ResponseEntity<PropertyDuplicateCheckResponse> duplicateMatches(
      StaffPrincipal principal, String address, String addressDetail, Long excludePropertyId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(queryService.duplicateCheck(principal, address, addressDetail, excludePropertyId));
  }

  @Operation(summary = "매물 상세")
  @GetMapping("/{propertyId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public PropertyDetailResponse detail(
      @PathVariable Long propertyId, @AuthenticationPrincipal StaffPrincipal principal) {
    return queryService.detail(principal, propertyId);
  }

  @Operation(
      summary = "매물 공통필드 수정",
      description = "If-Match에 현재 version을 보낸다. registrationStage=ACTIVE로 활성등록 전환한다.")
  @PatchMapping("/{propertyId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public PropertyUpdateResponse update(
      @PathVariable Long propertyId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return commandService.update(principal, propertyId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(
      summary = "매물 사진 업로드",
      description = "JPG, PNG, WebP, 파일당 10MB 이하, 매물당 20장까지. EXIF를 제거한다.")
  @PostMapping(path = "/{propertyId}/photos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @ResponseStatus(HttpStatus.CREATED)
  public PropertyPhotoResponse uploadPhoto(
      @PathVariable Long propertyId,
      @RequestPart(value = "file", required = false) MultipartFile file,
      @RequestParam(required = false) String description,
      @RequestParam(required = false) Integer sortOrder,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return photoService.upload(principal, propertyId, file, description, sortOrder);
  }

  @Operation(
      summary = "매물 사진 작은 그림",
      description =
          "긴 변 320픽셀 이하의 그림을 돌려준다. 512KB, 긴 변 1,280픽셀 이하인 WebP는 원본을 그대로 준다."
              + " ETag를 If-None-Match로 보내면 바뀌지 않은 그림은 304로 응답한다."
              + " 작은 그림을 만들 수 없는 사진은 404, 만드는 요청이 몰리면 429이다.")
  @GetMapping("/{propertyId}/photos/{photoId}/thumbnail")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<byte[]> photoThumbnail(
      @PathVariable Long propertyId,
      @PathVariable Long photoId,
      @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String knownEtag,
      @AuthenticationPrincipal StaffPrincipal principal) {
    var thumbnail = thumbnailService.read(principal, propertyId, photoId, knownEtag);
    var response =
        ResponseEntity.status(thumbnail.isPresent() ? HttpStatus.OK : HttpStatus.NOT_MODIFIED)
            .eTag(PropertyPhotoThumbnailService.etag(photoId))
            .header(HttpHeaders.CACHE_CONTROL, "private, no-cache");
    return thumbnail
        .map(
            image ->
                response
                    .contentType(MediaType.parseMediaType(image.contentType()))
                    .body(image.content()))
        .orElseGet(response::build);
  }

  @Operation(summary = "매물 사진 설명·정렬 순서 수정", description = "If-Match에 현재 매물 version을 보낸다.")
  @PatchMapping("/{propertyId}/photos/{photoId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public PropertyPhotoResponse updatePhoto(
      @PathVariable Long propertyId,
      @PathVariable Long photoId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return photoService.update(principal, propertyId, photoId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(
      summary = "매물 대표 사진 지정",
      description =
          "사진 하나를 맨 앞으로 옮기고 나머지는 지금 순서를 지킨다. If-Match에 현재 매물 version을 보낸다."
              + " 이미 맨 앞이면 version과 관계없이 바꾸지 않고 지금 순서를 돌려준다.")
  @PutMapping("/{propertyId}/cover-photo")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public PropertyPhotoOrderResponse setCoverPhoto(
      @PathVariable Long propertyId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @Valid @RequestBody PropertyCoverPhotoRequest body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return photoService.makeCover(
        principal, propertyId, body.photoId(), IfMatchVersion.parse(ifMatch));
  }

  @Operation(summary = "매물 사진 삭제")
  @DeleteMapping("/{propertyId}/photos/{photoId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deletePhoto(
      @PathVariable Long propertyId,
      @PathVariable Long photoId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    photoService.delete(principal, propertyId, photoId);
  }

  @Operation(
      summary = "카테고리 전용 커스텀 필드 값 입력·수정",
      description = "value가 null이면 저장된 값을 비운다. If-Match에 현재 매물 version을 보낸다.")
  @PutMapping("/{propertyId}/fields/{fieldDefinitionId}")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public PropertyFieldValueResponse putFieldValue(
      @PathVariable Long propertyId,
      @PathVariable Long fieldDefinitionId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return fieldValueService.put(
        principal, propertyId, fieldDefinitionId, IfMatchVersion.parse(ifMatch), body);
  }
}
