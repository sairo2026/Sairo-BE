package com.sairo.be.domain.home.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.home.dto.response.ViewPreferenceResponses.Entry;
import com.sairo.be.domain.home.dto.response.ViewPreferenceResponses.ViewPreference;
import com.sairo.be.domain.home.dto.response.ViewPreferenceResponses.ViewPreferenceList;
import com.sairo.be.domain.home.repository.ViewPreferenceRepository;
import com.sairo.be.domain.home.repository.ViewPreferenceRepository.PreferenceRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TimeRules;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class ViewPreferenceService {

  static final int MAX_KEYS = 50;
  static final int MAX_BYTES = 16 * 1024;
  private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9.-]{0,59}");
  private static final String EMPTY = "null";

  private final ViewPreferenceRepository repository;
  private final AdvisoryLock advisoryLock;
  private final ObjectMapper objectMapper;
  private final Clock clock;

  public ViewPreferenceService(
      ViewPreferenceRepository repository,
      AdvisoryLock advisoryLock,
      ObjectMapper objectMapper,
      Clock clock) {
    this.repository = repository;
    this.advisoryLock = advisoryLock;
    this.objectMapper = objectMapper;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public ViewPreferenceList list(StaffPrincipal principal) {
    return new ViewPreferenceList(
        repository.list(principal.membershipId()).stream()
            .map(
                row ->
                    new Entry(row.key(), row.version(), TimeRules.toDisplayOffset(row.updatedAt())))
            .toList());
  }

  @Transactional(readOnly = true)
  public ViewPreference get(StaffPrincipal principal, String key) {
    requireKey(key);
    return repository
        .find(principal.membershipId(), key)
        .map(this::response)
        .orElseGet(() -> new ViewPreference(key, null, 0L, null));
  }

  @Transactional
  public ViewPreference save(
      StaffPrincipal principal, String key, Long expectedVersion, JsonNode body) {
    requireKey(key);
    CustomerInput.requireObject(body, Set.of("value"));
    JsonNode value = body.get("value");
    if (value == null || !value.isObject()) {
      throw CustomerInput.invalid("value", FieldErrorCode.TYPE_MISMATCH, "value는 JSON 객체여야 합니다.");
    }
    String json = objectMapper.writeValueAsString(value);
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      throw CustomerInput.invalid("value", FieldErrorCode.OUT_OF_RANGE, "설정은 16KB 이하여야 합니다.");
    }
    if (hasNul(value)) {
      throw CustomerInput.invalid("value", FieldErrorCode.INVALID_FORMAT, "저장할 수 없는 문자가 있습니다.");
    }
    long member = principal.membershipId();
    if (expectedVersion != null) {
      return changed(member, key, json, expectedVersion);
    }
    advisoryLock.lockForTransaction("view-preference:" + member);
    PreferenceRow existing = repository.find(member, key).orElse(null);
    if (existing != null) {
      throw BusinessException.versionConflict(existing.version());
    }
    if (repository.count(member) >= MAX_KEYS) {
      throw CustomerInput.invalid(
          "key", FieldErrorCode.OUT_OF_RANGE, "설정은 한 사람당 " + MAX_KEYS + "개까지 저장할 수 있습니다.");
    }
    repository.insert(principal.officeId(), member, key, json, clock.instant());
    return repository.find(member, key).map(this::response).orElseThrow(this::notFound);
  }

  @Transactional
  public ViewPreference reset(StaffPrincipal principal, String key, long expectedVersion) {
    requireKey(key);
    return changed(principal.membershipId(), key, EMPTY, expectedVersion);
  }

  private ViewPreference changed(long member, String key, String json, long expectedVersion) {
    boolean saved = repository.update(member, key, json, expectedVersion, clock.instant());
    PreferenceRow current = repository.find(member, key).orElseThrow(this::notFound);
    if (!saved) {
      throw BusinessException.versionConflict(current.version());
    }
    return response(current);
  }

  private BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }

  private ViewPreference response(PreferenceRow row) {
    JsonNode value = objectMapper.readTree(row.value());
    return new ViewPreference(
        row.key(),
        value.isNull() ? null : value,
        row.version(),
        TimeRules.toDisplayOffset(row.updatedAt()));
  }

  private static boolean hasNul(JsonNode node) {
    if (node.isString()) {
      return node.stringValue().indexOf('\0') >= 0;
    }
    for (var field : node.properties()) {
      if (field.getKey().indexOf('\0') >= 0) {
        return true;
      }
    }
    for (JsonNode child : node) {
      if (hasNul(child)) {
        return true;
      }
    }
    return false;
  }

  private static void requireKey(String key) {
    if (!KEY.matcher(key).matches()) {
      throw CustomerInput.invalid("key", FieldErrorCode.INVALID_FORMAT, "설정 이름이 올바르지 않습니다.");
    }
  }
}
