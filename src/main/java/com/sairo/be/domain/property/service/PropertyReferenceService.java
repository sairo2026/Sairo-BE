package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.entity.PropertyOffer;
import com.sairo.be.domain.property.repository.PropertyOfferRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class PropertyReferenceService {

  /**
   * 매물 요약이다. listingClosed는 거래 제안이 있었지만 지금 진행 중인(AVAILABLE, NEGOTIATING) 제안이 하나도 없는 경우다. 계약이 체결돼 모든
   * 제안이 완료됐거나 철회된 매물이며, 방문 후보로 새로 담을 수 없다.
   */
  public record PropertySummary(
      Long propertyId,
      Long officeId,
      String name,
      String address,
      String addressDetail,
      boolean archived,
      boolean listingClosed) {

    public PropertySummary(
        Long propertyId,
        Long officeId,
        String name,
        String address,
        String addressDetail,
        boolean archived) {
      this(propertyId, officeId, name, address, addressDetail, archived, false);
    }

    public String district() {
      if (address == null || address.isBlank()) {
        return "";
      }
      String[] tokens = address.strip().split("\s+");
      return tokens.length < 2 ? tokens[0] : tokens[0] + " " + tokens[1];
    }
  }

  private final PropertyRepository propertyRepository;
  private final PropertyOfferRepository offerRepository;

  public PropertyReferenceService(
      PropertyRepository propertyRepository, PropertyOfferRepository offerRepository) {
    this.propertyRepository = propertyRepository;
    this.offerRepository = offerRepository;
  }

  public Optional<PropertySummary> find(Long propertyId) {
    return propertyRepository
        .findById(propertyId)
        .map(property -> summary(property, closedListings(List.of(propertyId))));
  }

  public Map<Long, String> findNames(Long officeId, Collection<Long> propertyIds) {
    if (propertyIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, String> names = new LinkedHashMap<>();
    for (var property : propertyRepository.findNames(officeId, propertyIds)) {
      names.put(property.getId(), property.getName());
    }
    return names;
  }

  public Map<Long, PropertySummary> findAll(Collection<Long> propertyIds) {
    Map<Long, PropertySummary> result = new LinkedHashMap<>();
    List<Property> properties = propertyRepository.findAllById(propertyIds);
    Set<Long> closed = closedListings(properties.stream().map(Property::getId).toList());
    for (Property property : properties) {
      result.put(property.getId(), summary(property, closed));
    }
    return result;
  }

  /** 거래 제안이 하나 이상 있고 그중 진행 중인 제안이 없는 매물 ID다. 제안이 아예 없는 매물은 닫힌 것으로 보지 않는다. */
  private Set<Long> closedListings(Collection<Long> propertyIds) {
    if (propertyIds.isEmpty()) {
      return Set.of();
    }
    Set<Long> withOffers = new HashSet<>();
    Set<Long> withActiveOffer = new HashSet<>();
    for (PropertyOffer offer : offerRepository.findByPropertyIdIn(propertyIds)) {
      withOffers.add(offer.getPropertyId());
      if (offer.getStatus().isActive()) {
        withActiveOffer.add(offer.getPropertyId());
      }
    }
    withOffers.removeAll(withActiveOffer);
    return withOffers;
  }

  private static PropertySummary summary(Property property, Set<Long> closedListings) {
    return new PropertySummary(
        property.getId(),
        property.getOfficeId(),
        property.getName(),
        property.getAddress(),
        property.getAddressDetail(),
        property.isArchived(),
        closedListings.contains(property.getId()));
  }
}
