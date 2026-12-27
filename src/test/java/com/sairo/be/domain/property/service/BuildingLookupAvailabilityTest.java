package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.security.access.LaunchAccess;
import com.sairo.be.global.web.controller.LaunchAvailabilityController;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BuildingLookupAvailabilityTest {

  @ParameterizedTest
  @CsvSource({
    "false, false, false, false",
    "false, false, true, false",
    "false, true, false, false",
    "false, true, true, false",
    "true, false, false, false",
    "true, false, true, false",
    "true, true, false, false",
    "true, true, true, true"
  })
  void 설정과_두_공식_조회가_모두_준비된_경우만_공개한다(
      boolean enabled, boolean register, boolean search, boolean expected) {
    var settings =
        new BuildingLookupSettings(
            enabled,
            register ? "fixture" : "  ",
            search ? "fixture" : "",
            "https://hub.example.test",
            "https://search.example.test",
            2000,
            3000,
            8000,
            8000);
    var access = new LaunchAccess(true, false, true, false, settings);
    var response = new LaunchAvailabilityController(access).availability();

    assertThat(response.getBody())
        .isEqualTo(new LaunchAccess.Availability(true, false, true, false, expected, true));
  }
}
