package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.dto.request.OfficeChangeRequestCreateRequest;
import com.sairo.be.domain.office.dto.response.OfficeChangeRequestItemResponse;
import com.sairo.be.domain.office.dto.response.OfficeChangeRequestResponse;
import com.sairo.be.domain.office.dto.response.OfficeDetailResponse;
import com.sairo.be.domain.office.entity.ChangeRequestStatus;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeChangeRequest;
import com.sairo.be.domain.office.entity.OfficeChangeType;
import com.sairo.be.domain.office.entity.OfficeEntityType;
import com.sairo.be.domain.office.mapper.OfficeMapper;
import com.sairo.be.domain.office.repository.OfficeChangeRequestRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.StatusFilter;
import jakarta.servlet.http.HttpSession;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OfficeInfoService {

  private static final String REPRESENTATIVE_PHONE = "representativePhone";
  private static final String BUSINESS_PHONE = "businessContactPhone";
  private static final Set<String> CONTACT_KEYS = Set.of(REPRESENTATIVE_PHONE, BUSINESS_PHONE);

  private final OfficeRepository officeRepository;
  private final OfficeChangeRequestRepository changeRequestRepository;
  private final ChangeValuesCodec codec;
  private final StepUpState stepUpState;
  private final AdvisoryLock advisoryLock;

  public OfficeInfoService(
      OfficeRepository officeRepository,
      OfficeChangeRequestRepository changeRequestRepository,
      ChangeValuesCodec codec,
      StepUpState stepUpState,
      AdvisoryLock advisoryLock) {
    this.officeRepository = officeRepository;
    this.changeRequestRepository = changeRequestRepository;
    this.codec = codec;
    this.stepUpState = stepUpState;
    this.advisoryLock = advisoryLock;
  }

  @Transactional(readOnly = true)
  public OfficeDetailResponse current(StaffPrincipal principal) {
    Office office = requireOffice(principal.officeId());
    boolean full = principal.role() != StaffRole.DEPUTY;
    return OfficeMapper.toDetail(office, full, full);
  }

  @Transactional
  public OfficeDetailResponse updateContact(
      StaffPrincipal principal, long expectedVersion, Map<String, Object> body) {
    boolean changesRepresentative = body.containsKey(REPRESENTATIVE_PHONE);
    boolean changesBusiness = body.containsKey(BUSINESS_PHONE);
    if (body.isEmpty() || !CONTACT_KEYS.containsAll(body.keySet())) {
      throw OfficeInputRules.invalid(
          REPRESENTATIVE_PHONE,
          FieldErrorCode.NOT_ALLOWED,
          "representativePhone, businessContactPhone만 보낼 수 있습니다.");
    }
    String representativePhone =
        changesRepresentative
            ? contact(REPRESENTATIVE_PHONE, body.get(REPRESENTATIVE_PHONE))
            : null;
    String businessPhone =
        changesBusiness && body.get(BUSINESS_PHONE) != null
            ? contact(BUSINESS_PHONE, body.get(BUSINESS_PHONE))
            : null;
    Office office = requireCustomerOffice(principal.officeId());
    if (office.getVersion() != expectedVersion) {
      throw BusinessException.versionConflict(office.getVersion());
    }
    if (changesRepresentative) {
      office.changeRepresentativePhone(representativePhone);
    }
    if (changesBusiness) {
      office.changeBusinessContactPhone(businessPhone);
    }
    try {
      officeRepository.saveAndFlush(office);
    } catch (OptimisticLockingFailureException e) {
      throw BusinessException.versionConflict(office.getVersion() + 1);
    }
    return OfficeMapper.toDetail(office, true, true);
  }

  @Transactional
  public OfficeChangeRequestResponse createChangeRequest(
      StaffPrincipal principal, HttpSession session, OfficeChangeRequestCreateRequest request) {
    Map<String, String> values = validateValues(request.changeType(), request.requestedValues());
    stepUpState.require(session);
    advisoryLock.lockForTransaction("office-change-request:" + principal.officeId());
    if (changeRequestRepository.existsByOfficeIdAndStatus(
        principal.officeId(), ChangeRequestStatus.PENDING_REVIEW)) {
      throw new BusinessException(ErrorCode.PENDING_REGISTRATION_EXISTS);
    }
    Office office = requireCustomerOffice(principal.officeId());
    OfficeChangeRequest saved =
        changeRequestRepository.saveAndFlush(
            OfficeChangeRequest.submit(
                office.getId(),
                principal.membershipId(),
                request.changeType(),
                codec.write(values)));
    stepUpState.consume(session);
    return OfficeMapper.toChangeResponse(saved, values, office);
  }

  @Transactional(readOnly = true)
  public PageResponse<OfficeChangeRequestItemResponse> listChangeRequests(
      StaffPrincipal principal, String statusParam, PageQuery pageQuery) {
    Set<ChangeRequestStatus> statuses =
        StatusFilter.parse(
            statusParam, ChangeRequestStatus.class, EnumSet.allOf(ChangeRequestStatus.class));
    return PageResponse.from(
        changeRequestRepository.findByOfficeIdAndStatusIn(
            principal.officeId(),
            statuses,
            pageQuery.toPageable(Sort.by(Sort.Direction.DESC, "createdAt", "id"))),
        item -> OfficeMapper.toChangeItem(item, codec.read(item.getRequestedValues())));
  }

  private static String contact(String field, Object raw) {
    if (!(raw instanceof String phone)) {
      throw OfficeInputRules.invalid(field, FieldErrorCode.INVALID_FORMAT, "연락처 형식이 올바르지 않습니다.");
    }
    return OfficeInputRules.phone(field, phone);
  }

  private Office requireOffice(Long officeId) {
    return officeRepository
        .findById(officeId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private Office requireCustomerOffice(Long officeId) {
    Office office = requireOffice(officeId);
    if (office.getInternalTestId() != null) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return office;
  }

  private Map<String, String> validateValues(OfficeChangeType type, Map<String, String> raw) {
    Map<String, String> values = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : raw.entrySet()) {
      if (!type.allowedKeys().contains(entry.getKey())) {
        throw OfficeInputRules.invalid(
            "requestedValues." + entry.getKey(), FieldErrorCode.NOT_ALLOWED, "변경 종류에 맞지 않는 항목입니다.");
      }
      values.put(entry.getKey(), validateValue(entry.getKey(), entry.getValue()));
    }
    if (type == OfficeChangeType.ADDRESS && !values.containsKey("address")) {
      throw OfficeInputRules.invalid(
          "requestedValues.address", FieldErrorCode.REQUIRED, "주소를 입력해야 합니다.");
    }
    return values;
  }

  private String validateValue(String key, String raw) {
    String field = "requestedValues." + key;
    return switch (key) {
      case "businessRegistrationNumber" -> OfficeInputRules.businessNumberWithChecksum(field, raw);
      case "representativePhone" -> OfficeInputRules.phone(field, raw);
      case "entityType" -> {
        try {
          yield OfficeEntityType.valueOf(raw == null ? "" : raw.strip()).name();
        } catch (IllegalArgumentException e) {
          throw OfficeInputRules.invalid(field, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 사업자 유형입니다.");
        }
      }
      case "address" -> InputRules.requireText(field, raw, 1, 300);
      case "registrationAuthority" -> InputRules.requireText(field, raw, 1, 100);
      case "realEstateLicenseNumber" -> InputRules.requireText(field, raw, 1, 30);
      default -> InputRules.requireText(field, raw, 1, 50);
    };
  }
}
