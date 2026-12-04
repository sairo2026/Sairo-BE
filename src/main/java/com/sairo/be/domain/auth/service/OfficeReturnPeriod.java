package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.repository.AccessContextQueryRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.ObjectStorage.DownloadDeadlineExceededException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class OfficeReturnPeriod {
  private final AccessContextQueryRepository queryRepository;

  public OfficeReturnPeriod(AccessContextQueryRepository queryRepository) {
    this.queryRepository = queryRepository;
  }

  Optional<Instant> deadline(Long officeId) {
    return queryRepository
        .findSubscription(officeId)
        .filter(subscription -> "ENDED".equals(subscription.status()))
        .map(
            subscription ->
                subscription.endedAt() == null
                    ? Instant.MIN
                    : subscription.endedAt().plus(AccessContextService.RETURN_PERIOD));
  }

  public DownloadWindow downloadWindow(Long officeId, Instant now, Duration normalTtl) {
    Instant normalExpiry = now.plus(normalTtl);
    Optional<Instant> limit = deadline(officeId);
    if (limit.isEmpty()) {
      return new DownloadWindow(now, normalExpiry, false);
    }
    Instant deadline = limit.get();
    Instant end = deadline.isBefore(normalExpiry) ? deadline : normalExpiry;
    if (Duration.between(now, end).compareTo(Duration.ofSeconds(1)) < 0) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return new DownloadWindow(now, end, true);
  }

  public record DownloadWindow(Instant issuedAt, Instant expiresAt, boolean returnLimited) {
    public String issueUrl(ObjectStorage storage, String key) {
      if (!returnLimited) {
        return storage.issueDownloadUrl(key, Duration.between(issuedAt, expiresAt)).toString();
      }
      try {
        return storage.issueDownloadUrlUntil(key, issuedAt, expiresAt).toString();
      } catch (DownloadDeadlineExceededException e) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
    }
  }
}
