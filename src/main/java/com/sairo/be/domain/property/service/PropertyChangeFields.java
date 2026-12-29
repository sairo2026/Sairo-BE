package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.entity.PropertyAttributes;
import java.util.LinkedHashMap;
import java.util.Map;

final class PropertyChangeFields {

  private PropertyChangeFields() {}

  static Map<String, Object> of(PropertyAttributes attributes) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("name", attributes.name());
    fields.put("address", attributes.address());
    fields.put("addressDetail", attributes.addressDetail());
    fields.put("exclusiveAreaSqm", attributes.exclusiveAreaSqm());
    fields.put("commonAreaSqm", attributes.commonAreaSqm());
    fields.put("supplyAreaSqm", attributes.supplyAreaSqm());
    fields.put("landAreaSqm", attributes.landAreaSqm());
    fields.put("grossFloorAreaSqm", attributes.grossFloorAreaSqm());
    fields.put("moveInDate", attributes.moveInDate());
    fields.put("moveInNegotiable", attributes.moveInNegotiable());
    fields.put("maintenanceFeeAmount", attributes.maintenanceFeeAmount());
    fields.put("maintenanceFeeItems", attributes.maintenanceFeeItems());
    fields.put("occupancyStatus", attributes.occupancyStatus());
    fields.put("description", attributes.description());
    fields.put("memo", attributes.memo());
    fields.put("referenceLeaseEndDate", attributes.referenceLeaseEndDate());
    fields.put("referenceLeaseEndSource", attributes.referenceLeaseEndSource());
    fields.put("duplicateOverrideReason", attributes.duplicateOverrideReason());
    return fields;
  }
}
