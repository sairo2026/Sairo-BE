package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;

import com.sairo.be.domain.legal.service.OfficeSubprocessingRestriction;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
@TestPropertySource(properties = "sairo.privacy.subprocessing-consent.launch-guard=true")
class CustomerEmailLaunchGuardIntegrationTest extends VisitIntegrationTestBase {

  private static final String EMAIL = "guard-customer@example.test";

  @MockitoSpyBean private OfficeSubprocessingRestriction restriction;

  @Test
  void 고객_이메일_인증이_열려_있어도_재위탁_게이트가_꺼져_있으면_발송을_거절한다() throws Exception {
    String token = existingLink("010-5555-7777");

    assertError(
        mockMvc.perform(
            jsonPostAs("/api/public/customer-visit-links/" + token + "/portal/otp", "{}", null)),
        ErrorCode.FEATURE_NOT_OPEN);

    assertThat(mailSender.sent().stream().filter(m -> EMAIL.equals(m.to())).count()).isZero();
  }

  @Test
  void 대기_중_인증번호가_없으면_인증번호_확인은_기존처럼_TOKEN_INVALID로_답한다() throws Exception {
    String token = existingLink("010-5555-7778");

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + token + "/portal/verify",
                "{\"code\":\"123456\"}",
                null)),
        ErrorCode.TOKEN_INVALID);
  }

  private String existingLink(String phone) throws Exception {
    // 운영에서 차단 정책보다 먼저 만들어진 링크를 구성한다.
    doReturn(false).when(restriction).customerDataWriteBlocked(anyLong());
    try {
      var owner = newStaff(OfficeMembershipRole.OWNER);
      Cookie cookie = cookieOf(owner);
      long customerId = createCustomer(cookie, "Guard QA", phone, owner.membership().getId());
      jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", EMAIL, customerId);
      LocalDate start = today().plusDays(10);
      long coordinationId =
          createCoordination(
                  cookie, customerId, null, start, start.plusDays(3), newProperty(cookie))
              .get("coordinationId")
              .longValue();
      return issueToken(cookie, coordinationId);
    } finally {
      doCallRealMethod().when(restriction).customerDataWriteBlocked(anyLong());
    }
  }
}
