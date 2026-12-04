package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.repository.AccessContextQueryRepository;
import com.sairo.be.domain.auth.repository.AccessContextQueryRepository.SubscriptionRow;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.access.AccessRequest;
import com.sairo.be.global.security.access.AccessStage;
import com.sairo.be.global.security.access.AccessStageResult;
import com.sairo.be.global.security.access.AccessStageType;
import java.time.Clock;
import java.time.Instant;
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

  private final AccessContextQueryRepository queryRepository;
  private final Clock clock;

  public ReturnPeriodAccessStage(AccessContextQueryRepository queryRepository, Clock clock) {
    this.queryRepository = queryRepository;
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
        queryRepository
            .findSubscription(request.subject().officeId())
            .filter(subscription -> "ENDED".equals(subscription.status()))
            .map(this::returnPeriodExpired)
            .orElse(false);
    return expired ? AccessStageResult.deny(ErrorCode.FORBIDDEN) : AccessStageResult.allow();
  }

  private static boolean isRecoveryPath(String path) {
    PathContainer requestPath = PathContainer.parsePath(path);
    return RECOVERY_PATHS.stream().anyMatch(pattern -> pattern.matches(requestPath));
  }

  private boolean returnPeriodExpired(SubscriptionRow subscription) {
    Instant endedAt = subscription.endedAt();
    return endedAt == null
        || !clock.instant().isBefore(endedAt.plus(AccessContextService.RETURN_PERIOD));
  }
}
