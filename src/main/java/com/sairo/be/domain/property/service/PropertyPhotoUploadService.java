package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.PropertyPhotoResponse;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.PrincipalSessions;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class PropertyPhotoUploadService {
  private static final Pattern KEY =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
  private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
  private static final RateLimitRule PARTS =
      RateLimitRule.of("property-photo-part", 120, Duration.ofMinutes(1));
  private static final RateLimitRule STARTS =
      RateLimitRule.of("property-photo-start", 30, Duration.ofMinutes(1));
  private static final Set<String> FIELDS = Set.of("size", "sha256", "description", "sortOrder");

  private final PhotoUploadBuffer buffer;
  private final PropertyPhotoService photos;
  private final PrincipalSessions sessions;
  private final IdempotentRequests idempotency;
  private final RequestRateLimiter limits;
  private final ObjectMapper mapper;

  public PropertyPhotoUploadService(
      PhotoUploadBuffer buffer,
      PropertyPhotoService photos,
      PrincipalSessions sessions,
      IdempotentRequests idempotency,
      RequestRateLimiter limits,
      ObjectMapper mapper) {
    this.buffer = buffer;
    this.photos = photos;
    this.sessions = sessions;
    this.idempotency = idempotency;
    this.limits = limits;
    this.mapper = mapper;
  }

  public void part(
      StaffPrincipal principal,
      long propertyId,
      String session,
      String key,
      int index,
      int size,
      InputStream input,
      long length) {
    var owner = owner(principal, propertyId, session, key);
    limits.hit(index == 0 ? STARTS : PARTS, String.valueOf(owner.officeId()));
    try {
      PhotoUploadBuffer.validateSize(size);
      photos.checkPartAccess(principal, propertyId);
    } catch (BusinessException failure) {
      if (failure.getErrorCode() != ErrorCode.RATE_LIMITED) {
        buffer.cancel(owner, key);
      }
      throw failure;
    }
    buffer.append(owner, key, index, size, input, length);
  }

  public PropertyPhotoResponse complete(
      StaffPrincipal principal, long propertyId, String session, String key, JsonNode body) {
    var owner = owner(principal, propertyId, session, key);
    limits.hit(PARTS, String.valueOf(owner.officeId()));
    if (body == null
        || !body.isObject()
        || !FIELDS.containsAll(body.propertyNames())
        || !body.path("size").isIntegralNumber()
        || !body.path("size").canConvertToInt()
        || !body.path("sha256").isString()
        || !HASH.matcher(body.path("sha256").asString()).matches()
        || (body.hasNonNull("description") && !body.get("description").isString())
        || (body.hasNonNull("sortOrder")
            && (!body.get("sortOrder").isIntegralNumber()
                || !body.get("sortOrder").canConvertToInt()))) {
      buffer.cancel(owner, key);
      throw invalid();
    }
    int size = body.get("size").intValue();
    String hash = body.get("sha256").asString();
    String description = body.hasNonNull("description") ? body.get("description").asString() : null;
    Integer order = body.hasNonNull("sortOrder") ? body.get("sortOrder").intValue() : null;
    return buffer.finish(
        owner,
        key,
        size,
        original -> {
          PhotoUploadBuffer.validateSize(size);
          if (original != null && !digest(original).equals(hash)) {
            throw invalid();
          }
          // DB에는 정규화된 요청의 해시와 사진 ID만 남긴다. 서명 URL은 매번 새로 발급한다.
          var identity =
              mapper
                  .createObjectNode()
                  .put("officeId", owner.officeId())
                  .put("userId", owner.userId())
                  .put("session", owner.session())
                  .put("propertyId", propertyId)
                  .put("size", size)
                  .put("sha256", hash)
                  .put("description", description)
                  .put("sortOrder", order);
          return photos.finishUpload(
              principal,
              propertyId,
              original,
              description,
              order,
              save -> {
                if (!sessions.isActive(session)) {
                  throw new BusinessException(ErrorCode.UNAUTHENTICATED);
                }
                return idempotency.execute(
                    principal, "property-photo-upload", key, identity, Long.class, save);
              });
        });
  }

  public void cancel(StaffPrincipal principal, long propertyId, String session, String key) {
    buffer.cancel(owner(principal, propertyId, session, key), key);
  }

  private static PhotoUploadBuffer.Owner owner(
      StaffPrincipal principal, long propertyId, String session, String key) {
    if (session == null) {
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    }
    if (key == null || !KEY.matcher(key).matches()) {
      throw invalid();
    }
    return new PhotoUploadBuffer.Owner(
        principal.officeId(),
        principal.userId(),
        principal.membershipId(),
        propertyId,
        PrincipalSessions.opaqueId(session));
  }

  private static String digest(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static BusinessException invalid() {
    return new BusinessException(ErrorCode.INVALID_REQUEST);
  }
}
