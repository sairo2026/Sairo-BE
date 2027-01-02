package com.sairo.be.domain.migration.controller;

import com.sairo.be.support.IntegrationTest;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.migration.new-fields-enabled=false",
      "sairo.migration.sessions-enabled=false",
      "sairo.import.large-upload-enabled=false"
    })
class TemplateImportSwitchesOffIntegrationTest extends TemplateImportChecks {}
