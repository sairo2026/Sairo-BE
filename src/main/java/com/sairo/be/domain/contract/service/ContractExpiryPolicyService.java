package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.dto.response.ExpiryNoticePolicyResponse;
import com.sairo.be.domain.contract.repository.ContractExpiryNoticeRepository;
import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** 사무소별 임대 만기 알림 기간을 읽고 바꾼다. 설정하지 않으면 기본 90, 30, 7일이다. */
@Profile("!migrate")
@Service
public class ContractExpiryPolicyService {

  static final int MIN_DAYS = 1;
  static final int MAX_DAYS = 365;
  static final int MAX_STAGES = 6;

  private final ContractExpiryNoticeRepository repository;
  private final ContractNoticeTimingService timings;

  public ContractExpiryPolicyService(
      ContractExpiryNoticeRepository repository, ContractNoticeTimingService timings) {
    this.repository = repository;
    this.timings = timings;
  }

  @Transactional(readOnly = true)
  public ExpiryNoticePolicyResponse get(StaffPrincipal principal) {
    return response(repository.findLeadDays(principal.officeId()));
  }

  /** leadDays가 null이면 기본값으로 되돌린다. 배열이면 전체를 대체한다. */
  @Transactional
  public ExpiryNoticePolicyResponse update(StaffPrincipal principal, JsonNode body) {
    CustomerInput.requireObject(body, Set.of("leadDays"));
    JsonNode node = body.get("leadDays");
    if (node == null) {
      throw CustomerInput.invalid("leadDays", FieldErrorCode.REQUIRED, "필수 항목입니다.");
    }
    List<Integer> days = node.isNull() ? null : parse(node);
    timings.replaceLeaseExpiry(principal, days);
    return response(days);
  }

  static List<Integer> parse(JsonNode node) {
    if (!node.isArray() || node.isEmpty() || node.size() > MAX_STAGES) {
      throw CustomerInput.invalid(
          "leadDays", FieldErrorCode.OUT_OF_RANGE, "1개 이상 6개 이하의 일수 배열이어야 합니다.");
    }
    TreeSet<Integer> unique = new TreeSet<>(Comparator.reverseOrder());
    for (JsonNode item : node) {
      if (!item.isIntegralNumber() || !item.canConvertToInt()) {
        throw CustomerInput.invalid("leadDays", FieldErrorCode.INVALID_VALUE, "정수여야 합니다.");
      }
      int value = item.intValue();
      if (value < MIN_DAYS || value > MAX_DAYS) {
        throw CustomerInput.invalid(
            "leadDays", FieldErrorCode.OUT_OF_RANGE, "1일 이상 365일 이하여야 합니다.");
      }
      if (!unique.add(value)) {
        throw CustomerInput.invalid("leadDays", FieldErrorCode.INVALID_VALUE, "중복된 일수가 있습니다.");
      }
    }
    return List.copyOf(unique);
  }

  private static ExpiryNoticePolicyResponse response(List<Integer> stored) {
    List<Integer> defaults = ContractExpiryNoticeService.DEFAULT_STAGES.reversed();
    return new ExpiryNoticePolicyResponse(
        stored == null ? defaults : stored.stream().sorted(Comparator.reverseOrder()).toList(),
        defaults,
        stored != null);
  }
}
