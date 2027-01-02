package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.ops.service.OfficeUsageLevels.Kind;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class OfficeUsageSettings {

  private final boolean enabled;
  private final OfficeUsageLevels levels;

  public OfficeUsageSettings(
      @Value("${sairo.office-usage.enabled:false}") boolean enabled,
      @Value("${sairo.office-usage.warn-percent:80}") int warnPercent,
      @Value("${sairo.office-usage.customer-limit:0}") long customers,
      @Value("${sairo.office-usage.property-limit:0}") long properties,
      @Value("${sairo.office-usage.task-limit:0}") long tasks,
      @Value("${sairo.office-usage.contract-limit:0}") long contracts,
      @Value("${sairo.office-usage.active-user-limit:0}") long activeUsers) {
    Map<Kind, Long> limits = new EnumMap<>(Kind.class);
    limits.put(Kind.CUSTOMER, customers);
    limits.put(Kind.PROPERTY, properties);
    limits.put(Kind.TASK, tasks);
    limits.put(Kind.CONTRACT, contracts);
    limits.put(Kind.ACTIVE_USER, activeUsers);
    this.enabled = enabled;
    this.levels = new OfficeUsageLevels(warnPercent, limits);
  }

  public boolean enabled() {
    return enabled;
  }

  public void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  public OfficeUsageLevels levels() {
    return levels;
  }
}
