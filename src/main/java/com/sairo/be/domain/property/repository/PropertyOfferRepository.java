package com.sairo.be.domain.property.repository;

import com.sairo.be.domain.property.entity.DealType;
import com.sairo.be.domain.property.entity.OfferStatus;
import com.sairo.be.domain.property.entity.PropertyOffer;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface PropertyOfferRepository extends JpaRepository<PropertyOffer, Long> {

  List<PropertyOffer> findByPropertyIdOrderById(Long propertyId);

  // The same predicate is used by the picker and by admission. A new imported
  // listing with no offers and no signed contracts is still open for visits.
  String CLOSED_LISTING =
      """
      ((EXISTS (SELECT 1 FROM property_offer recorded WHERE recorded.property_id = p.id)
          OR EXISTS (SELECT 1 FROM contract signed WHERE signed.office_id = p.office_id
            AND signed.property_id = p.id AND signed.contract_status = 'SIGNED'
            AND signed.duplicate_excluded_at IS NULL))
        AND NOT EXISTS (SELECT 1 FROM property_offer o WHERE o.property_id = p.id
          AND o.status IN ('AVAILABLE', 'NEGOTIATING')
          AND NOT EXISTS (SELECT 1 FROM contract signed WHERE signed.office_id = p.office_id
            AND signed.property_id = p.id AND signed.deal_type = o.deal_type
            AND signed.contract_status = 'SIGNED' AND signed.duplicate_excluded_at IS NULL)))
      """;

  @Query(
      value = "SELECT p.id FROM property p WHERE p.id IN (:propertyIds) AND " + CLOSED_LISTING,
      nativeQuery = true)
  List<Long> findClosedListingIds(Collection<Long> propertyIds);

  Optional<PropertyOffer> findByIdAndPropertyId(Long id, Long propertyId);

  boolean existsByPropertyIdAndDealTypeAndStatusInAndIdNot(
      Long propertyId, DealType dealType, Collection<OfferStatus> statuses, Long excludeId);
}
