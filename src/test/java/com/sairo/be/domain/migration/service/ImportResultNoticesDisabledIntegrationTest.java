package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ImportResultNoticesDisabledIntegrationTest extends ImportIntegrationTestBase {

  @Autowired private ImportResultNotices notices;

  @Test
  void 스위치를_켜지_않으면_가져오기_결과를_알리지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    executeBatch(cookie, readyCustomerBatch(cookie, "C-1,가람,,,"));

    assertThat(notices.tellSessions()).isZero();
    assertThat(count("notification")).isZero();
    assertThat(count("notification_feed_state")).isZero();
  }
}
