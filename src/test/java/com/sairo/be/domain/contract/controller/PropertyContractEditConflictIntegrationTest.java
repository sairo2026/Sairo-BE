package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OverlappingRequests;
import jakarta.servlet.http.Cookie;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PropertyContractEditConflictIntegrationTest extends ContractIntegrationTestBase {

  @Autowired private TransactionTemplate transaction;

  private ResultActions overlapped(Callable<?> earlier, Callable<ResultActions> later)
      throws Exception {
    return OverlappingRequests.secondWaitsForFirst(transaction, jdbcTemplate, earlier, later);
  }

  private ResultActions rename(String name, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPatchAs("/api/properties/" + property, "{\"name\":\"" + name + "\"}", cookie, 1));
  }

  private ResultActions correct(long contractId, String body, Cookie cookie, long version)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs("/api/contracts/" + contractId + "/corrections", body, cookie)
            .header("If-Match", version));
  }

  @Test
  void 같은_매물을_두_사람이_고치면_나중_사람은_버전_충돌을_받고_먼저_저장한_값이_남는다() throws Exception {
    Cookie other = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));

    ResultActions later =
        overlapped(
            () -> rename("먼저 저장", ownerCookie).andExpect(status().isOk()),
            () -> rename("나중 저장", other));

    assertError(later, ErrorCode.VERSION_CONFLICT).andExpect(jsonPath("$.currentVersion").value(2));
    assertThat(text("SELECT name FROM property WHERE id = ?", property)).isEqualTo("먼저 저장");
  }

  @Test
  void 같은_계약을_두_사람이_정정하면_나중_사람은_버전_충돌을_받고_먼저_저장한_값이_남는다() throws Exception {
    Cookie other = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long contract = createJeonse(property, today(), today().plusYears(2));
    long version = contractVersion(contract);
    String earlier = correctionOf(contract).put("depositAmount", 310_000_000L).toString();
    String late = correctionOf(contract).put("depositAmount", 320_000_000L).toString();

    ResultActions later =
        overlapped(
            () -> correct(contract, earlier, ownerCookie, version).andExpect(status().isCreated()),
            () -> correct(contract, late, other, version));

    assertError(later, ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").value(version + 1));
    assertThat(longValue("SELECT deposit_amount FROM contract WHERE id = ?", contract))
        .isEqualTo(310_000_000L);
  }
}
