package com.sairo.be.domain.visit.mapper;

import com.sairo.be.domain.property.service.PropertyReferenceService.PropertySummary;
import java.util.Set;

public record VisiblePropertyFields(
    String name, String address, String addressDetail, boolean listingClosed) {

  private enum Field {
    NAME,
    ADDRESS,
    ADDRESS_DETAIL,
    LISTING_STATE
  }

  private static final Set<Field> OWN =
      Set.of(Field.NAME, Field.ADDRESS, Field.ADDRESS_DETAIL, Field.LISTING_STATE);
  private static final Set<Field> SHARED = Set.of(Field.NAME, Field.ADDRESS, Field.LISTING_STATE);
  private static final Set<Field> SHARED_WITH_DETAIL =
      Set.of(Field.NAME, Field.ADDRESS, Field.ADDRESS_DETAIL, Field.LISTING_STATE);

  public static VisiblePropertyFields of(
      PropertySummary property, boolean crossOffice, boolean addressDetailShared) {
    Set<Field> allowed = !crossOffice ? OWN : addressDetailShared ? SHARED_WITH_DETAIL : SHARED;
    if (property == null) {
      return new VisiblePropertyFields("", null, null, false);
    }
    return new VisiblePropertyFields(
        allowed.contains(Field.NAME) ? property.name() : "",
        allowed.contains(Field.ADDRESS) ? property.address() : null,
        allowed.contains(Field.ADDRESS_DETAIL) ? property.addressDetail() : null,
        allowed.contains(Field.LISTING_STATE) && property.listingClosed());
  }
}
