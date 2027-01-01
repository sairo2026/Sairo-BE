package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.dto.response.PropertyDetailResponse;
import com.sairo.be.domain.property.dto.response.PropertyDuplicateCheckResponse;
import com.sairo.be.domain.property.dto.response.PropertyListItemResponse;
import com.sairo.be.domain.property.dto.response.PropertyListSliceResponse;
import com.sairo.be.domain.property.entity.AreaType;
import com.sairo.be.domain.property.entity.DealStatus;
import com.sairo.be.domain.property.entity.DealType;
import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.entity.RegistrationStage;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.domain.property.repository.PropertyReadRepository.ManualSearch;
import com.sairo.be.domain.property.repository.PropertyReadRepository.MoveInType;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.countjob.CountJobKeys;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.CappedPageResponse;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageTotals;
import com.sairo.be.global.support.SliceNavigation;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.VersionedId;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class PropertyQueryService {

  private final PropertyRepository propertyRepository;
  private final PropertyReadRepository readRepository;
  private final PropertyViewAssembler assembler;
  private final RecordScope recordScope;
  private final Clock clock;

  public PropertyQueryService(
      PropertyRepository propertyRepository,
      PropertyReadRepository readRepository,
      PropertyViewAssembler assembler,
      RecordScope recordScope,
      Clock clock) {
    this.propertyRepository = propertyRepository;
    this.readRepository = readRepository;
    this.assembler = assembler;
    this.recordScope = recordScope;
    this.clock = clock;
  }

  public CappedPageResponse<PropertyListItemResponse> list(
      StaffPrincipal principal, PropertyListRequest request, PageQuery pageQuery) {
    readRepository.useCustomPlans();
    PropertyReadRepository.ListFilter filter = toFilter(request);
    long officeId = principal.officeId();
    long offset = (long) pageQuery.page() * pageQuery.size();
    int fetch = pageQuery.size() + 1;
    Long member = recordScope.member(principal);
    boolean exactTotal =
        member == null && filter.keyword() == null && filter.unfiltered() && !filter.archived();
    PropertyReadRepository.PropertyPage page;
    if (member != null) {
      page =
          new PropertyReadRepository.PropertyPage(
              readRepository.findVisibleRows(officeId, member, filter, null, fetch, offset),
              readRepository.countVisible(officeId, member, filter, BoundedCount.MAX_LIMIT));
    } else if (filter.keyword() != null) {
      page = readRepository.findKeywordPageBounded(officeId, filter, fetch, offset);
    } else {
      page =
          new PropertyReadRepository.PropertyPage(
              readRepository.findListRows(officeId, filter, fetch, offset),
              exactTotal
                  ? readRepository.countList(officeId, filter)
                  : readRepository.countListBounded(officeId, filter, BoundedCount.MAX_LIMIT));
    }
    var rows = page.rows().subList(0, Math.min(page.rows().size(), pageQuery.size()));
    var totals =
        exactTotal
            ? new PageTotals.Resolved(page.total(), false, page.rows().size() > pageQuery.size())
            : PageTotals.resolve(page.total(), page.rows().size(), pageQuery.size(), offset);
    return CappedPageResponse.of(
        listItems(officeId, member, filter, rows), pageQuery.page(), pageQuery.size(), totals);
  }

  public PropertyListSliceResponse slice(
      StaffPrincipal principal,
      PropertyListRequest request,
      PageQuery page,
      String cursor,
      String edge,
      Integer requestedPage) {
    readRepository.useCustomPlans();
    var filter = toFilter(request);
    long officeId = principal.officeId();
    long offset = (long) page.page() * page.size();
    var navigation = SliceNavigation.of(requestedPage, cursor, edge, filter.sort(), "p.updated_at");
    Long member = recordScope.member(principal);
    List<PropertyReadRepository.ListRow> rows;
    if (member != null) {
      rows =
          readRepository.findVisibleRows(
              officeId,
              member,
              filter,
              navigation.seekMode() ? navigation.seek() : null,
              page.size() + 1,
              navigation.seekMode() ? 0 : offset);
    } else if (navigation.seekMode()) {
      rows = readRepository.findSeekRows(officeId, filter, page.size() + 1, navigation.seek());
    } else {
      rows =
          filter.keyword() == null
              ? readRepository.findSliceRows(officeId, filter, page.size() + 1, offset)
              : readRepository.findKeywordSlice(officeId, filter, page.size() + 1, offset);
    }
    var result =
        navigation.finish(
            rows,
            page.size(),
            row ->
                SliceNavigation.key(
                    navigation.effective(), row.updatedAt(), row.createdAt(), row.name()),
            PropertyReadRepository.ListRow::propertyId,
            page.page());
    return new PropertyListSliceResponse(
        listItems(officeId, member, filter, result.rows()),
        page.page(),
        page.size(),
        result.hasNext(),
        result.nextCursor(),
        result.prevCursor(),
        result.hasPrevious());
  }

  public long countForJob(
      StaffPrincipal principal, PropertyListRequest request, String marker, long timeoutMillis) {
    readRepository.prepareJobCount(timeoutMillis, marker);
    return readRepository.countList(principal.officeId(), toFilter(request));
  }

  public BoundedCount countBounded(
      StaffPrincipal principal, PropertyListRequest request, int limit) {
    var filter = toFilter(request);
    readRepository.useCustomPlans();
    Long member = recordScope.member(principal);
    if (member != null) {
      return BoundedCount.ofProbe(
          readRepository.countVisible(principal.officeId(), member, filter, limit), limit);
    }
    if (filter.unfiltered() && !filter.archived()) {
      return BoundedCount.exact(readRepository.countList(principal.officeId(), filter));
    }
    return BoundedCount.ofProbe(
        readRepository.countListBounded(principal.officeId(), filter, limit), limit);
  }

  public List<VersionedId> bulkTargets(long officeId, PropertyListRequest request, int limit) {
    var filter = toFilter(request);
    readRepository.useCustomPlans();
    return readRepository.findTargets(officeId, filter, limit);
  }

  private List<PropertyListItemResponse> listItems(
      long officeId,
      Long member,
      PropertyReadRepository.ListFilter filter,
      List<PropertyReadRepository.ListRow> rows) {
    List<Long> ids = rows.stream().map(PropertyReadRepository.ListRow::propertyId).toList();
    LocalDate today = TimeRules.displayDate(clock.instant());
    Map<Long, List<String>> owners =
        readRepository.findCurrentPartyNames(ids, "OWNER", today, officeId, member);
    Map<Long, List<String>> occupants =
        readRepository.findCurrentPartyNames(ids, "OCCUPANT", today, officeId, member);
    Map<Long, List<PropertyReadRepository.OfferRow>> offers =
        filter.manualSearch() == null
            ? readRepository.findActiveOffers(ids)
            : readRepository.findMatchingOffers(officeId, ids, filter);
    Map<Long, LocalDate> leaseEnds = readRepository.findContractLeaseEnds(ids);
    Map<Long, PropertyReadRepository.CoverPhotoRow> covers = readRepository.findCoverPhotos(ids);
    return rows.stream()
        .map(
            row ->
                PropertyMapper.toListItem(
                    row,
                    owners.getOrDefault(row.propertyId(), List.of()),
                    occupants.getOrDefault(row.propertyId(), List.of()),
                    offers.getOrDefault(row.propertyId(), List.of()),
                    leaseEnds.get(row.propertyId()),
                    covers.get(row.propertyId())))
        .toList();
  }

  public PropertyDetailResponse detail(StaffPrincipal principal, Long propertyId) {
    Property property =
        propertyRepository
            .findByIdAndOfficeId(propertyId, principal.officeId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return PropertyMapper.toDetail(assembler.assemble(property, true));
  }

  public PropertyDuplicateCheckResponse duplicateCheck(
      StaffPrincipal principal, String address, String addressDetail, Long excludePropertyId) {
    String normalizedAddress = InputRules.requireText("address", address, 1, 300);
    String normalizedDetail = InputRules.optionalText("addressDetail", addressDetail, 100);
    recordScope.countDuplicateCheck(principal);
    List<PropertyReadRepository.DuplicateRow> found =
        readRepository.findDuplicates(
            principal.officeId(), normalizedAddress, normalizedDetail, excludePropertyId, false);
    Set<Long> visible =
        recordScope.visible(
            principal,
            Target.PROPERTY,
            found.stream().map(PropertyReadRepository.DuplicateRow::propertyId).toList());
    Boolean overlap = recordScope.member(principal) == null ? null : visible.size() < found.size();
    return new PropertyDuplicateCheckResponse(
        found.stream()
            .filter(row -> visible.contains(row.propertyId()))
            .map(
                row ->
                    new PropertyDuplicateCheckResponse.Match(
                        row.propertyId(),
                        row.address(),
                        row.addressDetail(),
                        row.categoryName(),
                        row.registrationStage()))
            .toList(),
        overlap,
        Boolean.TRUE.equals(overlap) ? RecordScope.OVERLAP_MESSAGE : null);
  }

  private static final Map<String, String> SORT_COLUMNS =
      Map.of("updatedAt", "p.updated_at", "name", "p.name", "createdAt", "p.created_at");

  private static final String SEARCH_RULE_VERSION = "detail2";

  public static String countJobCondition(PropertyListRequest request) {
    var filter = toFilter(request).withoutSort();
    return SEARCH_RULE_VERSION + "#" + CountJobKeys.part(filter.keyword()) + "#" + filter;
  }

  public static PropertyReadRepository.ListFilter toFilter(PropertyListRequest request) {
    String keyword = request.keyword() == null ? null : request.keyword().strip();
    if (keyword != null && keyword.isEmpty()) {
      keyword = null;
    }
    if (keyword != null && InputRules.length(keyword) > InputRules.NAME_MAX) {
      throw invalid("keyword", FieldErrorCode.TOO_LONG, "검색어가 너무 깁니다.");
    }
    DealType dealType = enumValue("dealType", request.dealType(), DealType.class);
    AreaType areaType = enumValue("areaType", request.areaType(), AreaType.class);
    RegistrationStage stage =
        enumValue("registrationStage", request.registrationStage(), RegistrationStage.class);
    DealStatus dealStatus = enumValue("dealStatus", request.dealStatus(), DealStatus.class);
    if (dealStatus != null && !dealStatus.open() && request.searchScope() != null) {
      throw invalid("dealStatus", FieldErrorCode.NOT_ALLOWED, "이 검색 범위에는 진행 중인 거래 상태만 쓸 수 있습니다.");
    }
    if ((request.priceMin() != null || request.priceMax() != null) && dealType == null) {
      throw invalid("dealType", FieldErrorCode.REQUIRED, "가격 범위에는 거래유형이 필요합니다.");
    }
    if ((request.areaMin() != null || request.areaMax() != null) && areaType == null) {
      throw invalid("areaType", FieldErrorCode.REQUIRED, "면적 범위에는 면적 종류가 필요합니다.");
    }
    if (request.priceMin() != null && request.priceMin() < 0
        || request.priceMax() != null && request.priceMax() < 0) {
      throw invalid("priceMin", FieldErrorCode.OUT_OF_RANGE, "가격은 0 이상이어야 합니다.");
    }
    if (request.areaMin() != null && request.areaMin().signum() < 0
        || request.areaMax() != null && request.areaMax().signum() < 0) {
      throw invalid("areaMin", FieldErrorCode.OUT_OF_RANGE, "면적은 0 이상이어야 합니다.");
    }
    if (request.priceMin() != null
        && request.priceMax() != null
        && request.priceMin() > request.priceMax()) {
      throw new BusinessException(ErrorCode.INVALID_RANGE);
    }
    if (request.areaMin() != null
        && request.areaMax() != null
        && request.areaMin().compareTo(request.areaMax()) > 0) {
      throw new BusinessException(ErrorCode.INVALID_RANGE);
    }
    return new PropertyReadRepository.ListFilter(
        keyword,
        request.categoryId(),
        dealType,
        request.priceMin(),
        request.priceMax(),
        areaType,
        request.areaMin(),
        request.areaMax(),
        request.managingMembershipId(),
        stage,
        Boolean.TRUE.equals(request.archived()),
        ListSort.parse(request.sort(), SORT_COLUMNS),
        manualSearch(request),
        dealStatus);
  }

  private static ManualSearch manualSearch(PropertyListRequest request) {
    String scope = request.searchScope();
    if (scope == null) {
      if (request.region() != null || request.moveInType() != null || request.moveInBy() != null) {
        throw invalid("searchScope", FieldErrorCode.REQUIRED, "지역·입주 조건에는 AVAILABLE 범위가 필요합니다.");
      }
      return null;
    }
    boolean visit = "VISIT".equals(scope);
    if (visit && "DRAFT".equals(request.registrationStage())) {
      throw invalid("registrationStage", FieldErrorCode.NOT_ALLOWED, "임시저장 매물은 방문 후보로 선택할 수 없습니다.");
    }
    if (!visit && !"AVAILABLE".equals(scope)) {
      throw invalid("searchScope", FieldErrorCode.NOT_ALLOWED, "지원하는 검색 범위가 아닙니다.");
    }
    if (Boolean.TRUE.equals(request.archived())) {
      throw invalid("archived", FieldErrorCode.NOT_ALLOWED, "거래 가능 검색에는 보관 매물을 포함할 수 없습니다.");
    }
    List<String> regions =
        request.region() == null ? List.of() : PropertySearchRegion.patterns(request.region());
    if (request.region() != null && regions.isEmpty()) {
      throw invalid("region", FieldErrorCode.INVALID_VALUE, "시·도부터 순서대로 행정 구역을 입력해 주세요.");
    }
    MoveInType type = enumValue("moveInType", request.moveInType(), MoveInType.class);
    if (request.moveInBy() != null && type != null && type != MoveInType.FIXED) {
      throw invalid("moveInBy", FieldErrorCode.NOT_ALLOWED, "입주 기한은 입주일이 지정된 매물에만 적용합니다.");
    }
    return new ManualSearch(regions, type, request.moveInBy(), visit);
  }

  private static <E extends Enum<E>> E enumValue(String field, String raw, Class<E> type) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Enum.valueOf(type, raw.strip());
    } catch (IllegalArgumentException e) {
      throw invalid(field, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
