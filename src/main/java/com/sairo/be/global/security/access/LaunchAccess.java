package com.sairo.be.global.security.access;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

@Profile("!migrate")
@Component
public class LaunchAccess implements HandlerInterceptor {

  public enum Feature {
    MEMBER_SIGNUP,
    OFFICE_ADMISSION,
    CUSTOMER_INTAKE,
    CUSTOMER_EMAIL_VERIFICATION,
    OFFICE_ONSITE_APPROVAL
  }

  public record Availability(
      boolean memberSignup,
      boolean officeAdmission,
      boolean customerIntake,
      boolean customerEmailVerification) {}

  private final Availability availability;
  private final boolean officeOnsiteApproval;

  public LaunchAccess(
      @Value("${sairo.launch.member-signup:false}") boolean memberSignup,
      @Value("${sairo.launch.office-admission:false}") boolean officeAdmission,
      @Value("${sairo.launch.customer-intake:false}") boolean customerIntake,
      @Value("${sairo.launch.customer-email-verification:false}") boolean customerEmailVerification,
      @Value("${sairo.launch.office-onsite-approval:false}") boolean officeOnsiteApproval) {
    availability =
        new Availability(memberSignup, officeAdmission, customerIntake, customerEmailVerification);
    this.officeOnsiteApproval = officeOnsiteApproval;
  }

  public Availability availability() {
    return availability;
  }

  public void require(Feature feature) {
    if (switch (feature) {
      case MEMBER_SIGNUP -> !availability.memberSignup();
      case OFFICE_ADMISSION -> !availability.officeAdmission();
      case CUSTOMER_INTAKE -> !availability.customerIntake();
      case CUSTOMER_EMAIL_VERIFICATION -> !availability.customerEmailVerification();
      case OFFICE_ONSITE_APPROVAL -> !officeOnsiteApproval;
    }) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (handler instanceof HandlerMethod method) {
      RequiresLaunchFeature feature = method.getMethodAnnotation(RequiresLaunchFeature.class);
      if (feature != null) {
        for (Feature required : feature.value()) {
          require(required);
        }
      }
    }
    return true;
  }
}
