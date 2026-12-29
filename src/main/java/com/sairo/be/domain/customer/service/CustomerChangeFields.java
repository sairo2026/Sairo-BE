package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.entity.CustomerDemandCondition;
import java.util.LinkedHashMap;
import java.util.Map;

final class CustomerChangeFields {

  private CustomerChangeFields() {}

  static Map<String, Object> of(Customer customer) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("name", customer.getName());
    fields.put("phone", customer.getPhone());
    fields.put("secondaryPhone", customer.getSecondaryPhone());
    fields.put("email", customer.getEmail());
    fields.put("memo", customer.getMemo());
    fields.put("dataSource", customer.getDataSource());
    fields.put("processingBasis", customer.getProcessingBasis());
    fields.put("dataPurpose", customer.getDataPurpose());
    fields.put("retentionUntil", customer.getRetentionUntil());
    return fields;
  }

  static Map<String, Object> of(CustomerDemandCondition.Values values) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("dealType", values.dealType());
    fields.put("categoryId", values.categoryId());
    fields.put("priceMin", values.priceMin());
    fields.put("priceMax", values.priceMax());
    fields.put("depositMin", values.depositMin());
    fields.put("depositMax", values.depositMax());
    fields.put("rentMin", values.rentMin());
    fields.put("rentMax", values.rentMax());
    fields.put("areaMin", values.areaMin());
    fields.put("areaMax", values.areaMax());
    fields.put("moveInDate", values.moveInDate());
    return fields;
  }
}
