package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.PropertyBuildingSliceResponse;
import com.sairo.be.domain.customer.dto.response.PropertyBuildingUnitsResponse;
import com.sairo.be.domain.customer.repository.PropertyBuildingRepository;
import com.sairo.be.domain.customer.repository.PropertyBuildingRepository.UnitRow;
import com.sairo.be.domain.property.dto.response.PropertyListItemResponse;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.TimeRules;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class PropertyBuildingService {

  static final int GROUP_LIMIT = 1_000;
  static final int UNIT_LIMIT = 200;
  private static final int CURSOR_LIMIT = 2_000;

  private record Unit(UnitRow row, UnitAddress address) {}

  private final PropertyBuildingRepository buildingRepository;
  private final PropertyReadRepository propertyRepository;
  private final LinkedPeople linkedPeople;
  private final TimedReads timedReads;
  private final Clock clock;

  public PropertyBuildingService(
      PropertyBuildingRepository buildingRepository,
      PropertyReadRepository propertyRepository,
      LinkedPeople linkedPeople,
      TimedReads timedReads,
      Clock clock) {
    this.buildingRepository = buildingRepository;
    this.propertyRepository = propertyRepository;
    this.linkedPeople = linkedPeople;
    this.timedReads = timedReads;
    this.clock = clock;
  }

  public PropertyBuildingSliceResponse buildings(
      StaffPrincipal principal, Integer size, String cursor) {
    int pageSize = PageQuery.of(null, size).size();
    String after = cursor == null ? "" : decode(cursor);
    var rows =
        timedReads.require(
            budget ->
                buildingRepository.findBuildings(
                    principal.officeId(), after, pageSize + 1, GROUP_LIMIT + 1));
    boolean hasNext = rows.size() > pageSize;
    var page = rows.subList(0, Math.min(pageSize, rows.size()));
    return new PropertyBuildingSliceResponse(
        page.stream()
            .map(
                row ->
                    new PropertyBuildingSliceResponse.BuildingGroup(
                        row.address(),
                        Math.min(row.count(), GROUP_LIMIT),
                        row.count() > GROUP_LIMIT))
            .toList(),
        pageSize,
        hasNext,
        hasNext ? encode(page.getLast().key()) : null);
  }

  public PropertyBuildingUnitsResponse units(
      StaffPrincipal principal, String address, String dong) {
    return timedReads.require(budget -> units(principal.officeId(), address, dong));
  }

  private PropertyBuildingUnitsResponse units(long officeId, String address, String dong) {
    var rows = buildingRepository.findUnits(officeId, address, GROUP_LIMIT + 1);
    var units =
        rows.stream()
            .limit(GROUP_LIMIT)
            .map(row -> new Unit(row, UnitAddress.parse(row.addressDetail())))
            .sorted(
                Comparator.comparing(Unit::address, UnitAddress.ORDER)
                    .thenComparing(unit -> unit.row().propertyId()))
            .toList();
    TreeMap<String, Integer> dongs = new TreeMap<>(UnitAddress::compareDong);
    units.forEach(unit -> dongs.merge(unit.address().dong(), 1, Integer::sum));
    String wanted = dong == null ? null : UnitAddress.dongOf(dong);
    var chosen =
        units.stream()
            .filter(unit -> dong == null || Objects.equals(unit.address().dong(), wanted))
            .toList();
    var shown = chosen.subList(0, Math.min(UNIT_LIMIT, chosen.size()));
    List<Long> ids = shown.stream().map(unit -> unit.row().propertyId()).toList();
    var offers = propertyRepository.findActiveOffers(ids);
    var covers = propertyRepository.findCoverPhotos(ids);
    var people =
        linkedPeople.of(
            officeId, ids, TimeRules.displayDate(clock.instant()), FieldSearchService.LINKS);
    return new PropertyBuildingUnitsResponse(
        address,
        units.size(),
        rows.size() > GROUP_LIMIT,
        dongs.entrySet().stream()
            .map(
                entry ->
                    new PropertyBuildingUnitsResponse.DongCount(entry.getKey(), entry.getValue()))
            .toList(),
        shown.stream()
            .map(
                unit ->
                    new PropertyBuildingUnitsResponse.UnitItem(
                        unit.row().propertyId(),
                        unit.row().name(),
                        unit.row().addressDetail(),
                        unit.address().dong(),
                        unit.address().ho(),
                        unit.address().floor(),
                        unit.row().registrationStage(),
                        unit.row().occupancyStatus(),
                        unit.row().exclusiveArea(),
                        offers.getOrDefault(unit.row().propertyId(), List.of()).stream()
                            .map(PropertyBuildingService::offer)
                            .toList(),
                        PropertyMapper.coverPhoto(covers.get(unit.row().propertyId())),
                        people
                            .getOrDefault(unit.row().propertyId(), LinkedPeople.People.NONE)
                            .people(),
                        people
                            .getOrDefault(unit.row().propertyId(), LinkedPeople.People.NONE)
                            .more()))
            .toList(),
        chosen.size() > UNIT_LIMIT);
  }

  private static PropertyListItemResponse.ActiveOfferSummary offer(
      PropertyReadRepository.OfferRow offer) {
    return new PropertyListItemResponse.ActiveOfferSummary(
        offer.dealType(),
        offer.status(),
        offer.salePrice(),
        offer.depositAmount(),
        offer.monthlyRentAmount(),
        offer.premiumAmount());
  }

  private static String encode(String key) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(key.getBytes(StandardCharsets.UTF_8));
  }

  private static String decode(String cursor) {
    if (!cursor.isEmpty() && cursor.length() <= CURSOR_LIMIT) {
      try {
        String key =
            StandardCharsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(cursor)))
                .toString();
        if (!key.isEmpty() && key.indexOf('\0') < 0) {
          return key;
        }
      } catch (IllegalArgumentException | CharacterCodingException ignored) {
        throw invalidCursor();
      }
    }
    throw invalidCursor();
  }

  private static BusinessException invalidCursor() {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST,
        List.of(new FieldErrorItem("cursor", FieldErrorCode.INVALID_FORMAT, "이동 위치가 올바르지 않습니다.")));
  }
}
