package com.sairo.be.global.config;

import com.sairo.be.global.security.access.AccessInterceptor;
import com.sairo.be.global.security.access.ApproverPortalRateLimitInterceptor;
import com.sairo.be.global.security.access.LaunchAccess;
import com.sairo.be.global.security.access.OfficeWriteRestrictionInterceptor;
import com.sairo.be.global.security.access.ReconsentInterceptor;
import com.sairo.be.global.security.scope.RecordScopeInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Profile("!migrate")
@Configuration
public class AccessWebConfig implements WebMvcConfigurer {

  private final AccessInterceptor accessInterceptor;
  private final ReconsentInterceptor reconsentInterceptor;
  private final ApproverPortalRateLimitInterceptor approverPortalRateLimitInterceptor;
  private final OfficeWriteRestrictionInterceptor officeWriteRestrictionInterceptor;
  private final LaunchAccess launchAccess;
  private final RecordScopeInterceptor recordScopeInterceptor;

  public AccessWebConfig(
      AccessInterceptor accessInterceptor,
      ReconsentInterceptor reconsentInterceptor,
      ApproverPortalRateLimitInterceptor approverPortalRateLimitInterceptor,
      OfficeWriteRestrictionInterceptor officeWriteRestrictionInterceptor,
      LaunchAccess launchAccess,
      RecordScopeInterceptor recordScopeInterceptor) {
    this.accessInterceptor = accessInterceptor;
    this.reconsentInterceptor = reconsentInterceptor;
    this.approverPortalRateLimitInterceptor = approverPortalRateLimitInterceptor;
    this.officeWriteRestrictionInterceptor = officeWriteRestrictionInterceptor;
    this.launchAccess = launchAccess;
    this.recordScopeInterceptor = recordScopeInterceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(accessInterceptor).addPathPatterns("/api/**").order(0);
    registry.addInterceptor(reconsentInterceptor).addPathPatterns("/api/**").order(1);
    registry.addInterceptor(officeWriteRestrictionInterceptor).addPathPatterns("/api/**").order(1);
    registry.addInterceptor(launchAccess).addPathPatterns("/api/**").order(2);
    registry.addInterceptor(recordScopeInterceptor).addPathPatterns("/api/**").order(2);
    registry
        .addInterceptor(approverPortalRateLimitInterceptor)
        .addPathPatterns("/api/approver-portal/**")
        .order(2);
  }
}
