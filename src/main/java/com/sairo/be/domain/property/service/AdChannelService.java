package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.request.AdRequests.AdChannelCreateRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdChannelUpdateRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdContactUpdateRequest;
import com.sairo.be.domain.property.dto.response.AdResponses.AdChannelListView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdChannelView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdContactView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdReconciliationItemView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdReconciliationView;
import com.sairo.be.domain.property.entity.AdTypes.AdFormat;
import com.sairo.be.domain.property.repository.AdChannelRepository;
import com.sairo.be.domain.property.repository.AdChannelRepository.ChannelRow;
import com.sairo.be.domain.property.repository.AdChannelRepository.ContactRow;
import com.sairo.be.domain.property.repository.AdChannelRepository.MonthRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.PhoneNumbers;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class AdChannelService {

  private static final int CHANNEL_LIMIT = 30;
  private static final int NAME_MAX = 50;

  private final AdSettings settings;
  private final AdChannelRepository channels;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;

  public AdChannelService(
      AdSettings settings, AdChannelRepository channels, AdvisoryLock advisoryLock, Clock clock) {
    this.settings = settings;
    this.channels = channels;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public AdChannelListView list(StaffPrincipal principal) {
    if (!settings.enabled()) {
      return new AdChannelListView(false, null, List.of());
    }
    return new AdChannelListView(
        true,
        channels.contact(principal.officeId()).map(AdChannelService::view).orElse(null),
        channels.channels(principal.officeId()).stream().map(AdChannelService::view).toList());
  }

  @Transactional
  public AdContactView updateContact(
      StaffPrincipal principal, AdContactUpdateRequest request, String ifMatch) {
    settings.requireEnabled();
    if (!PhoneNumbers.isContactNumber(request.registeredPhone())) {
      throw AdInput.invalid("registeredPhone", FieldErrorCode.INVALID_FORMAT, "전화번호 형식이어야 합니다.");
    }
    lock(principal);
    AdInput.requireVersion(
        channels.contact(principal.officeId()).map(ContactRow::version).orElse(null), ifMatch);
    channels.saveContact(
        principal.officeId(),
        request.registeredPhone().strip(),
        principal.membershipId(),
        clock.instant());
    return view(channels.contact(principal.officeId()).orElseThrow());
  }

  @Transactional
  public AdChannelView create(StaffPrincipal principal, AdChannelCreateRequest request) {
    settings.requireEnabled();
    String name = InputRules.requireText("name", request.name(), 1, NAME_MAX);
    lock(principal);
    List<ChannelRow> existing = channels.channels(principal.officeId());
    requireUniqueName(existing, name, null);
    if (existing.size() >= CHANNEL_LIMIT) {
      throw AdInput.invalid(
          "name", FieldErrorCode.OUT_OF_RANGE, "채널은 " + CHANNEL_LIMIT + "개까지 만들 수 있습니다.");
    }
    Long id = channels.insert(principal.officeId(), name, request.format(), clock.instant());
    return view(channels.find(principal.officeId(), id).orElseThrow());
  }

  @Transactional
  public AdChannelView update(
      StaffPrincipal principal, Long channelId, AdChannelUpdateRequest request, String ifMatch) {
    settings.requireEnabled();
    lock(principal);
    ChannelRow row =
        channels
            .lock(principal.officeId(), channelId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    AdInput.requireVersion(row.version(), ifMatch);
    String name = row.name();
    if (request.name() != null) {
      name = InputRules.requireText("name", request.name(), 1, NAME_MAX);
      requireUniqueName(channels.channels(principal.officeId()), name, channelId);
    }
    AdFormat format = request.format() == null ? row.format() : request.format();
    boolean active = request.active() == null ? row.active() : request.active();
    channels.update(channelId, name, format, active, clock.instant());
    return view(channels.find(principal.officeId(), channelId).orElseThrow());
  }

  @Transactional
  public AdReconciliationItemView updateMonth(
      StaffPrincipal principal,
      Long channelId,
      String monthText,
      int reportedCount,
      String ifMatch) {
    settings.requireEnabled();
    LocalDate month = AdInput.month("month", monthText);
    channels
        .lock(principal.officeId(), channelId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    AdInput.requireVersion(channels.monthVersion(channelId, month).orElse(null), ifMatch);
    channels.saveMonth(
        principal.officeId(),
        channelId,
        month,
        reportedCount,
        principal.membershipId(),
        clock.instant());
    return channels.reconciliation(principal.officeId(), month).stream()
        .filter(row -> row.channelId().equals(channelId))
        .map(AdChannelService::view)
        .findFirst()
        .orElseThrow();
  }

  @Transactional(readOnly = true)
  public AdReconciliationView reconciliation(StaffPrincipal principal, String monthText) {
    settings.requireEnabled();
    LocalDate month = AdInput.month("month", monthText);
    return new AdReconciliationView(
        YearMonth.from(month).toString(),
        channels.reconciliation(principal.officeId(), month).stream()
            .map(AdChannelService::view)
            .toList());
  }

  private void lock(StaffPrincipal principal) {
    advisoryLock.lockForTransaction("ad-channel:" + principal.officeId());
  }

  private static void requireUniqueName(List<ChannelRow> rows, String name, Long exceptId) {
    if (rows.stream().anyMatch(row -> row.name().equals(name) && !row.id().equals(exceptId))) {
      throw AdInput.invalid("name", FieldErrorCode.NOT_ALLOWED, "같은 이름의 채널이 있습니다.");
    }
  }

  private static AdContactView view(ContactRow row) {
    return new AdContactView(row.registeredPhone(), row.version());
  }

  private static AdChannelView view(ChannelRow row) {
    return new AdChannelView(
        row.id(), row.name(), row.format().name(), row.active(), row.version());
  }

  private static AdReconciliationItemView view(MonthRow row) {
    return new AdReconciliationItemView(
        row.channelId(),
        row.channelName(),
        row.reportedCount(),
        row.recordedCount(),
        row.linkedCustomerCount(),
        row.reportedCount() == null ? null : row.reportedCount() - row.recordedCount(),
        row.version());
  }
}
