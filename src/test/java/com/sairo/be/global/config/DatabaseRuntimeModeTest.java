package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;

class DatabaseRuntimeModeTest {

  @ParameterizedTest
  @CsvSource({
    "POST, /api/ops/auth/invitations/accept, true, false",
    "GET, /api/ops/privacy-requests, true, false",
    "POST, /api/archive-grants, true, false",
    "GET, /api/archive-grants/current, false, true",
    "POST, /api/archive-grants/42/documents/export, false, true",
    "POST, /api/privacy-requests, false, true",
    "POST, /api/public/privacy-intakes, false, true",
    "POST, /api/webhooks/kakao/unlink, false, true",
    "GET, /actuator/health, false, false"
  })
  void restrictsHttpEntryPoints(String method, String path, boolean member, boolean operator) {
    MockHttpServletRequest request = new MockHttpServletRequest(method, path);
    assertThat(DatabaseRuntimeMode.MEMBER.blockedRequests().matches(request)).isEqualTo(member);
    assertThat(DatabaseRuntimeMode.OPERATOR.blockedRequests().matches(request)).isEqualTo(operator);
    assertThat(DatabaseRuntimeMode.LEGACY.blockedRequests().matches(request)).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "MEMBER, true, false, false",
    "OPERATOR, true, false, false",
    "MEMBER, false, true, false",
    "MEMBER, false, false, true"
  })
  void rejectsConflictingProcessConfiguration(
      DatabaseRuntimeMode mode, boolean flyway, boolean batch, boolean bootstrap) {
    assertThatIllegalStateException()
        .isThrownBy(
            () -> new DatabaseRuntimeConfig().databaseRuntimeMode(mode, flyway, batch, bootstrap));
  }
}
