package com.sairo.be.domain.auth.service;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeReturnPeriod;
import com.sairo.be.global.security.access.AccessRequest;
import com.sairo.be.global.security.access.AccessStage;
import com.sairo.be.global.security.access.AccessStageResult;
import com.sairo.be.global.security.access.AccessStageType;
import java.time.Clock;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

@Profile("!migrate")
@Component
public class ReturnPeriodAccessStage implements AccessStage {

  private static final PathPatternParser PARSER = new PathPatternParser();
  private static final List<PathPattern> RECOVERY_PATHS =
      List.of(
              "/api/billing/**",
              "/api/subscriptions/**",
              "/api/refund-requests/**",
              "/api/offices/current/auth-status",
              "/api/offices/current/close",
              "/api/memberships/me/leave")
          .stream()
          .map(PARSER::parse)
          .toList();

  private final OfficeReturnPeriod returnPeriod;
  private final Clock clock;

  public ReturnPeriodAccessStage(OfficeReturnPeriod returnPeriod, Clock clock) {
    this.returnPeriod = returnPeriod;
    this.clock = clock;
  }

  @Override
  public AccessStageType type() {
    return AccessStageType.SUBSCRIPTION_STATE;
  }

  @Override
  public AccessStageResult evaluate(AccessRequest request) {
    if (!request.permission().requiresApprovedMembership() || isRecoveryPath(request.path())) {
      return AccessStageResult.allow();
    }
    boolean expired =
        returnPeriod
            .deadline(request.subject().officeId())
            .map(end -> !clock.instant().isBefore(end))
            .orElse(false);
    return expired ? AccessStageResult.deny(ErrorCode.FORBIDDEN) : AccessStageResult.allow();
  }

  private static boolean isRecoveryPath(String path) {
    PathContainer requestPath = PathContainer.parsePath(path);
    return RECOVERY_PATHS.stream().anyMatch(pattern -> pattern.matches(requestPath));
  }
}
