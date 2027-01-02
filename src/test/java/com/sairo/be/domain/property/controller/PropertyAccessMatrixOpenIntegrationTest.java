package com.sairo.be.domain.property.controller;

import com.sairo.be.support.IntegrationTest;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.work.assigned-edit-only=false")
class PropertyAccessMatrixOpenIntegrationTest extends PropertyAccessMatrixIntegrationTest {

  @Override
  boolean assignedEditOnly() {
    return false;
  }
}
