package com.sairo.be.global.security.access;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.CoOwnerAuthority;
import com.sairo.be.global.security.OperatorAuthentication;
import com.sairo.be.global.security.OperatorDeviceActivity;
import com.sairo.be.global.security.OperatorTrustedDeviceState;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.SecurityEventLog;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

@Slf4j
@Profile("!migrate")
@Component
public class AccessInterceptor implements HandlerInterceptor {

  private final AccessPolicy accessPolicy;
  private final String frontendBaseUrl;
  private final OperatorDeviceActivity trustedDevices;
  private final CoOwnerAuthority coOwners;

  public AccessInterceptor(
      AccessPolicy accessPolicy,
      OperatorDeviceActivity trustedDevices,
      CoOwnerAuthority coOwners,
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl) {
    this.accessPolicy = accessPolicy;
    this.trustedDevices = trustedDevices;
    this.coOwners = coOwners;
    this.frontendBaseUrl = frontendBaseUrl;
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws IOException {
    if (!(handler instanceof HandlerMethod handlerMethod)) {
      return true;
    }
    RequiresAccess annotation = findAnnotation(handlerMethod);
    if (annotation == null) {
      log.error("접근 권한 값이 선언되지 않은 핸들러입니다. handler={}", handlerMethod.getShortLogMessage());
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    AccessSubject subject = AccessSubject.from(authentication);
    try {
      accessPolicy.check(
          new AccessRequest(
              requiredPermission(annotation, handlerMethod, subject),
              subject,
              request.getMethod(),
              request.getRequestURI()));
    } catch (BusinessException e) {
      RedirectOnUnauthenticated redirect =
          handlerMethod.getMethodAnnotation(RedirectOnUnauthenticated.class);
      if (redirect != null && e.getErrorCode() == ErrorCode.UNAUTHENTICATED) {
        response.sendRedirect(
            frontendBaseUrl + redirect.value() + "?error=" + ErrorCode.UNAUTHENTICATED.name());
        return false;
      }
      if (e.getErrorCode() == ErrorCode.FORBIDDEN) {
        logAccessDenied(request, subject);
      }
      throw e;
    }
    RequiresOperatorRole roleAnnotation = findRoleAnnotation(handlerMethod);
    if (roleAnnotation != null && !hasAnyRole(authentication, roleAnnotation)) {
      logAccessDenied(request, subject);
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (annotation.value() == AccessPermission.OPERATOR
        && authentication instanceof OperatorAuthentication operator) {
      var session = request.getSession(false);
      var device = OperatorTrustedDeviceState.deviceId(session);
      if (device != null
          && !trustedDevices.recordActivity(
              device,
              operator.getPrincipal().operatorId(),
              request.getHeader(HttpHeaders.USER_AGENT))) {
        session.invalidate();
        SecurityContextHolder.clearContext();
        throw new BusinessException(ErrorCode.UNAUTHENTICATED);
      }
    }
    return true;
  }

  private AccessPermission requiredPermission(
      RequiresAccess annotation, HandlerMethod handlerMethod, AccessSubject subject) {
    if (annotation.value() != AccessPermission.OWNER
        || !subject.hasApprovedMembership()
        || subject.role() != StaffRole.AGENT) {
      return annotation.value();
    }
    CoOwnerAllowed allowed = handlerMethod.getMethodAnnotation(CoOwnerAllowed.class);
    return allowed != null
            && coOwners.allows(subject.officeId(), subject.membershipId(), allowed.value())
        ? AccessPermission.AGENT_OR_OWNER
        : annotation.value();
  }

  private static void logAccessDenied(HttpServletRequest request, AccessSubject subject) {
    SecurityEventLog.of(SecurityEventLog.Type.ACCESS_DENIED_BURST_CANDIDATE)
        .route(SecurityEventLog.routeOf(request))
        .principal(subject.type())
        .role(subject.role())
        .log();
  }

  private static boolean hasAnyRole(Authentication authentication, RequiresOperatorRole required) {
    if (!(authentication instanceof OperatorAuthentication operator)) {
      return false;
    }
    for (var role : required.value()) {
      if (operator.getPrincipal().hasRole(role)) {
        return true;
      }
    }
    return false;
  }

  public static RequiresAccess findAnnotation(HandlerMethod handlerMethod) {
    RequiresAccess onMethod =
        AnnotatedElementUtils.findMergedAnnotation(handlerMethod.getMethod(), RequiresAccess.class);
    if (onMethod != null) {
      return onMethod;
    }
    return AnnotatedElementUtils.findMergedAnnotation(
        handlerMethod.getBeanType(), RequiresAccess.class);
  }

  private static RequiresOperatorRole findRoleAnnotation(HandlerMethod handlerMethod) {
    RequiresOperatorRole onMethod =
        AnnotatedElementUtils.findMergedAnnotation(
            handlerMethod.getMethod(), RequiresOperatorRole.class);
    if (onMethod != null) {
      return onMethod;
    }
    return AnnotatedElementUtils.findMergedAnnotation(
        handlerMethod.getBeanType(), RequiresOperatorRole.class);
  }
}
