package com.sairo.be.demo.service;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

final class DemoWorkspace {

  private final DemoIdentity.Office office;
  private final Map<String, Long> customers = new HashMap<>();
  private final Map<String, Instant> customerCreatedAt = new HashMap<>();
  private final Map<String, Long> properties = new HashMap<>();
  private final Map<String, Instant> propertyCreatedAt = new HashMap<>();
  private final Map<String, Long> contracts = new HashMap<>();

  DemoWorkspace(DemoIdentity.Office office) {
    this.office = office;
  }

  DemoIdentity.Office office() {
    return office;
  }

  long officeId() {
    return office.officeId();
  }

  void putCustomer(String key, long id, Instant createdAt) {
    customers.put(key, id);
    customerCreatedAt.put(key, createdAt);
  }

  long customer(String key) {
    return require(customers, key);
  }

  Instant customerCreatedAt(String key) {
    return customerCreatedAt.get(key);
  }

  void putProperty(String key, long id, Instant createdAt) {
    properties.put(key, id);
    propertyCreatedAt.put(key, createdAt);
  }

  long property(String key) {
    return require(properties, key);
  }

  Instant propertyCreatedAt(String key) {
    return propertyCreatedAt.get(key);
  }

  void putContract(String key, long id) {
    contracts.put(key, id);
  }

  long contract(String key) {
    return require(contracts, key);
  }

  int customerCount() {
    return customers.size();
  }

  int propertyCount() {
    return properties.size();
  }

  int contractCount() {
    return contracts.size();
  }

  private static long require(Map<String, Long> values, String key) {
    Long value = values.get(key);
    if (value == null) {
      throw new IllegalArgumentException(key);
    }
    return value;
  }
}
