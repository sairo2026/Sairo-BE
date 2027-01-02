package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OverlappingRequests;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class VisitManagerEditConflictIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private TransactionTemplate transaction;

  private ResultActions handTo(
      TestData.Staff manager, long coordinationId, Cookie cookie, long version) throws Exception {
    return mockMvc.perform(
        jsonPatchAs(
            coordinationUrl(coordinationId) + "/manager",
            "{\"managerMembershipId\":" + manager.membership().getId() + "}",
            cookie,
            version));
  }

  @Test
  void 같은_방문의_담당자를_두_사람이_바꾸면_나중_사람은_버전_충돌을_받고_먼저_바꾼_담당자가_남는다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff earlier = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    TestData.Staff late = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    long version = coordinationVersion(f.coordinationId());

    ResultActions later =
        OverlappingRequests.secondWaitsForFirst(
            transaction,
            jdbcTemplate,
            () ->
                handTo(earlier, f.coordinationId(), f.cookie(), version).andExpect(status().isOk()),
            () -> handTo(late, f.coordinationId(), cookieOf(late), version));

    assertError(later, ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").value(coordinationVersion(f.coordinationId())));
    assertThat(
            count(
                "SELECT count(*) FROM visit_coordination WHERE id = ? AND manager_membership_id ="
                    + " ?",
                f.coordinationId(),
                earlier.membership().getId()))
        .isEqualTo(1);
  }
}
