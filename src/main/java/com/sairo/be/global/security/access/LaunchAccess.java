package com.sairo.be.global.security.access;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import io.swagger.v3.oas.annotations.media.Schema;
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
    CUSTOMER_EMAIL_VERIFICATION
  }

  @FunctionalInterface
  public interface BuildingLookupAvailability {
    boolean buildingLookupAvailable();
  }

  public record Availability(
      boolean memberSignup,
      boolean officeAdmission,
      boolean customerIntake,
      boolean customerEmailVerification,
      @Schema(
              accessMode = Schema.AccessMode.READ_ONLY,
              description = "건물 검색과 건축물대장 조회가 모두 설정되어 있는지 표시한다. 외부 서비스의 실시간 상태는 별도다.")
          boolean buildingLookupAvailable,
      @Schema(
              accessMode = Schema.AccessMode.READ_ONLY,
              description = "공유 업무와 공동 담당 API를 제공한다. 실제 권한은 사무소와 요청자별로 검사한다.")
          boolean workSharingAvailable) {}

  private final Availability availability;

  public LaunchAccess(
      @Value("${sairo.launch.member-signup:false}") boolean memberSignup,
      @Value("${sairo.launch.office-admission:false}") boolean officeAdmission,
      @Value("${sairo.launch.customer-intake:false}") boolean customerIntake,
      @Value("${sairo.launch.customer-email-verification:false}") boolean customerEmailVerification,
      BuildingLookupAvailability buildingLookup) {
    availability =
        new Availability(
            memberSignup,
            officeAdmission,
            customerIntake,
            customerEmailVerification,
            buildingLookup.buildingLookupAvailable(),
            true);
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
        require(feature.value());
      }
    }
    return true;
  }
}
