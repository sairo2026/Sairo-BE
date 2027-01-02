package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ImportRelationDisabledIntegrationTest extends ImportIntegrationTestBase {

  @Test
  void 기본_설정은_대표에게도_관계_복원을_열지_않는다() throws Exception {
    var owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String action : List.of("preview", "confirm")) {
      assertError(
          mockMvc.perform(jsonPostAs("/api/import-relations/" + action, "{}", owner)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
  }
}
