package com.sairo.be.global.port;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage.DownloadDeadlineExceededException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

public interface OfficeReturnPeriod {
  Optional<Instant> deadline(Long officeId);

  default DownloadWindow downloadWindow(Long officeId, Instant now, Duration normalTtl) {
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

  record DownloadWindow(Instant issuedAt, Instant expiresAt, boolean returnLimited) {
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

    public String issueNoStoreUrl(ObjectStorage storage, String key) {
      if (!returnLimited) {
        return storage
            .issueNoStoreDownloadUrl(key, Duration.between(issuedAt, expiresAt))
            .toString();
      }
      try {
        return storage.issueNoStoreDownloadUrlUntil(key, issuedAt, expiresAt).toString();
      } catch (DownloadDeadlineExceededException e) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
    }

    public String issueAttachmentUrl(ObjectStorage storage, String key) {
      if (!returnLimited) {
        return storage
            .issueAttachmentDownloadUrl(key, Duration.between(issuedAt, expiresAt))
            .toString();
      }
      try {
        return storage.issueAttachmentDownloadUrlUntil(key, issuedAt, expiresAt).toString();
      } catch (DownloadDeadlineExceededException e) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
    }
  }
}
