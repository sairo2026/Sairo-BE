package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.dto.request.AppSessionRequest;
import com.sairo.be.domain.auth.dto.response.AppSessionResponse;
import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.AccessJudgement;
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
    Exchange exchange = new Exchange(principal, true, 3L);
    when(service.exchange(any(), any(), any())).thenReturn(exchange);
    doThrow(new BusinessException(ErrorCode.APP_LOGIN_CODE_INVALID))
        .when(service)
        .confirmUnchanged(exchange);

    assertThatThrownBy(
            () ->
                controller.exchange(
                    new AppSessionRequest("c".repeat(43), "v".repeat(43)), request, response))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));

    InOrder order = inOrder(sessions, service);
    order.verify(sessions).begin(request, response, principal);
    order.verify(service).confirmUnchanged(exchange);
    order.verify(sessions).end(request);
    verify(access, never()).judge(any());
  }

  @Test
  void 재확인이_뜻밖의_오류로_실패해도_방금_만든_세션은_끝낸다() {
    Exchange exchange = new Exchange(principal, true, 3L);
    when(service.exchange(any(), any(), any())).thenReturn(exchange);
    doThrow(new IllegalStateException("저장소 장애")).when(service).confirmUnchanged(exchange);

    assertThatThrownBy(
            () ->
                controller.exchange(
                    new AppSessionRequest("c".repeat(43), "v".repeat(43)), request, response))
        .isInstanceOf(IllegalStateException.class);

    verify(sessions).end(request);
  }

  @Test
  void 재확인을_통과하면_세션을_끝내지_않는다() {
    Exchange exchange = new Exchange(principal, true, 3L);
    when(service.exchange(any(), any(), any())).thenReturn(exchange);
    when(access.judge(5L))
        .thenReturn(
            new AccessJudgement(
                AccessCondition.ACTIVE,
                4L,
                "OWNER",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null));

    AppSessionResponse result =
        controller.exchange(
            new AppSessionRequest("c".repeat(43), "v".repeat(43)), request, response);

    verify(sessions, never()).end(any());
    verify(access, times(1)).judge(any());
    assertThat(result.access().userId()).isEqualTo(5L);
  }
}
