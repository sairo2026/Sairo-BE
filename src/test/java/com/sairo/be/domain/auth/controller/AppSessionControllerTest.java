package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.dto.request.AppSessionRequest;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.AppSessionService;
import com.sairo.be.domain.auth.service.AppSessionService.Exchange;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.MemberSessionManager;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AppSessionControllerTest {

  private final AppSessionService service = mock(AppSessionService.class);
  private final AccessContextService access = mock(AccessContextService.class);
  private final MemberSessionManager sessions = mock(MemberSessionManager.class);
  private final AppSessionController controller =
      new AppSessionController(service, access, sessions);
  private final StaffPrincipal principal = new StaffPrincipal(5L, 7L, 9L, "직원", StaffRole.AGENT);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  @Test
  void 세션을_만든_뒤_연결이_해제돼_있으면_방금_만든_세션을_끝내고_교환을_거절한다() {
    when(service.exchange(any(), any(), any())).thenReturn(new Exchange(principal, true));
    doThrow(new BusinessException(ErrorCode.APP_LOGIN_CODE_INVALID))
        .when(service)
        .confirmStillLinked(5L);

    assertThatThrownBy(
            () ->
                controller.exchange(
                    new AppSessionRequest("c".repeat(43), "v".repeat(43)), request, response))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));

    InOrder order = inOrder(sessions, service);
    order.verify(sessions).begin(request, response, principal);
    order.verify(service).confirmStillLinked(5L);
    order.verify(sessions).end(request);
    verify(access, never()).judge(any());
  }
}
