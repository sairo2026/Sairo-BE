package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.dto.response.PushPreferencesResponse;
import com.sairo.be.domain.home.entity.PushCategory;
import com.sairo.be.domain.home.repository.PushPreferenceRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class PushPreferenceService {

  private static final List<String> MANDATORY =
      Arrays.stream(PushCategory.values()).filter(PushCategory::mandatory).map(Enum::name).toList();

  private final PushPreferenceRepository repository;
  private final Clock clock;
  private final PushAudience audience;
  private final boolean enabled;

  public PushPreferenceService(
      PushPreferenceRepository repository,
      Clock clock,
      PushAudience audience,
      @Value("${sairo.push.enabled:false}") boolean enabled) {
    this.repository = repository;
    this.clock = clock;
    this.audience = audience;
    this.enabled = enabled;
  }

  @Transactional(readOnly = true)
  public PushPreferencesResponse get(long userId, Long officeId) {
    requireOpen(officeId);
    Map<String, Boolean> categories = new LinkedHashMap<>();
    repository.optionalCategories(userId).forEach((key, on) -> categories.put(key.name(), on));
    return new PushPreferencesResponse(categories, MANDATORY);
  }

  @Transactional
  public PushPreferencesResponse update(long userId, Long officeId, Map<String, Boolean> changes) {
    requireOpen(officeId);
    Map<PushCategory, Boolean> accepted = new TreeMap<>();
    changes.forEach(
        (name, enabled) -> {
          PushCategory category =
              PushCategory.optional().stream()
                  .filter(known -> known.name().equals(name))
                  .findFirst()
                  .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_REQUEST));
          if (enabled == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
          }
          accepted.put(category, enabled);
        });
    Instant now = clock.instant();
    accepted.forEach((category, enabled) -> repository.save(userId, category, enabled, now));
    return get(userId, officeId);
  }

  private void requireOpen(Long officeId) {
    if (!enabled || !audience.includes(officeId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }
}
