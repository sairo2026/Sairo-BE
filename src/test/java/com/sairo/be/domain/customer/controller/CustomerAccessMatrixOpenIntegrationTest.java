package com.sairo.be.domain.customer.controller;

import com.sairo.be.support.IntegrationTest;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.work.assigned-edit-only=false")
class CustomerAccessMatrixOpenIntegrationTest extends CustomerAccessMatrixIntegrationTest {

  @Override
  boolean assignedEditOnly() {
    return false;
  }
}
