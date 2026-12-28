package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.repository.PropertyOfferRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import java.util.Collection;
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

  /** 거래 제안 또는 체결 계약이 있고 현재 유효한 제안이 없으면 새 방문 후보에서 제외한다. */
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

  public Optional<PropertySummary> findVisitCandidate(Long propertyId) {
    return propertyRepository
        .findById(propertyId)
        .filter(Property::isActive)
        .filter(property -> !property.isArchived())
        .map(property -> summary(property, closedListings(List.of(propertyId))))
        .filter(summary -> !summary.listingClosed());
  }

  public Optional<PropertySummary> find(Long propertyId) {
    return propertyRepository
        .findById(propertyId)
        .map(property -> summary(property, closedListings(List.of(propertyId))));
  }

  public Map<Long, String> findNamesOfVisibleProperties(Collection<Long> propertyIds) {
    if (propertyIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, String> names = new LinkedHashMap<>();
    for (var property : propertyRepository.findNames(propertyIds)) {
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

  private Set<Long> closedListings(Collection<Long> propertyIds) {
    if (propertyIds.isEmpty()) {
      return Set.of();
    }
    return Set.copyOf(offerRepository.findClosedListingIds(propertyIds));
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
