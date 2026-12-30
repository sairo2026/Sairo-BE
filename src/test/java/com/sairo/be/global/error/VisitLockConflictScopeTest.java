package com.sairo.be.global.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.controller.BillingController;
import com.sairo.be.domain.customer.controller.CustomerConsultationController;
import com.sairo.be.domain.property.controller.PropertyLifecycleController;
import com.sairo.be.domain.visit.controller.VisitScheduleItemController;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

class VisitLockConflictScopeTest {

  @AfterEach
  void clearRequest() {
    RequestContextHolder.resetRequestAttributes();
  }

  private static Stream<Arguments> handlers() {
    return Stream.of(
        Arguments.of(VisitScheduleItemController.class, null, "40P01", 409),
        Arguments.of(VisitScheduleItemController.class, null, "55P03", 409),
        Arguments.of(VisitScheduleItemController.class, null, "40001", 500),
        Arguments.of(CustomerConsultationController.class, "merge", "55P03", 409),
        Arguments.of(PropertyLifecycleController.class, "delete", "55P03", 409),
        Arguments.of(PropertyLifecycleController.class, "restore", "55P03", 500),
        Arguments.of(BillingController.class, null, "40P01", 500),
        Arguments.of(BillingController.class, null, "55P03", 500));
  }

  @ParameterizedTest
  @MethodSource("handlers")
  void 방문_잠금을_쓰는_요청만_수정_충돌로_응답한다(
      Class<?> controller, String method, String sqlState, int expected) {
    var request = new MockHttpServletRequest();
    request.setAttribute(
        HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE, handler(controller, method));
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

    var response =
        new GlobalExceptionHandler()
            .handleDataAccess(
                new CannotAcquireLockException("lock", new SQLException("lock", sqlState)));

    assertThat(response.getStatusCode().value()).isEqualTo(expected);
  }

  private static HandlerMethod handler(Class<?> controller, String name) {
    return Arrays.stream(controller.getDeclaredMethods())
        .filter(method -> !method.isSynthetic())
        .filter(method -> name == null || method.getName().equals(name))
        .findFirst()
        .map(method -> new HandlerMethod(org.mockito.Mockito.mock(controller), method))
        .orElseThrow();
  }
}
