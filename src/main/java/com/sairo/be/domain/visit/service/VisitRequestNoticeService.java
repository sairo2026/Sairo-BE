package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.dto.response.VisitRequestNoticeListResponse;
import com.sairo.be.domain.visit.entity.VisitRequest;
import com.sairo.be.domain.visit.entity.VisitRequestNotice;
import com.sairo.be.domain.visit.mapper.VisitRequestMapper;
import com.sairo.be.domain.visit.repository.VisitRequestNoticeRepository;
import com.sairo.be.domain.visit.repository.VisitRequestRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.PageQuery;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class VisitRequestNoticeService {

  private static final int LIST_LIMIT = 200;

  private final VisitRequestNoticeRepository noticeRepository;
  private final VisitRequestRepository requestRepository;
  private final RecordScope recordScope;
  private final Clock clock;

  public VisitRequestNoticeService(
      VisitRequestNoticeRepository noticeRepository,
      VisitRequestRepository requestRepository,
      RecordScope recordScope,
      Clock clock) {
    this.noticeRepository = noticeRepository;
    this.requestRepository = requestRepository;
    this.recordScope = recordScope;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public VisitRequestNoticeListResponse list(
      StaffPrincipal principal, boolean unreadOnly, Integer pageNumber, Integer pageSize) {
    boolean legacy = pageNumber == null && pageSize == null;
    PageQuery query = legacy ? null : PageQuery.of(pageNumber, pageSize);
    int number = legacy ? 0 : query.page();
    int size = legacy ? LIST_LIMIT : query.size();
    PageRequest page = PageRequest.of(number, size);
    boolean narrowed = recordScope.member(principal) != null;
    List<VisitRequestNotice> notices =
        narrowed
            ? noticeRepository.findManaged(principal.membershipId(), unreadOnly, page)
            : unreadOnly
                ? noticeRepository
                    .findByRecipientMembershipIdAndReadAtIsNullOrderByCreatedAtDescIdDesc(
                        principal.membershipId(), page)
                : noticeRepository.findByRecipientMembershipIdOrderByCreatedAtDescIdDesc(
                    principal.membershipId(), page);
    long total =
        narrowed
            ? noticeRepository.countManaged(principal.membershipId(), unreadOnly)
            : unreadOnly
                ? noticeRepository.countByRecipientMembershipIdAndReadAtIsNull(
                    principal.membershipId())
                : noticeRepository.countByRecipientMembershipId(principal.membershipId());
    Map<Long, Long> coordinations = new HashMap<>();
    for (VisitRequest request :
        requestRepository.findAllById(
            notices.stream().map(VisitRequestNotice::getRequestId).distinct().toList())) {
      coordinations.put(request.getId(), request.getCoordinationId());
    }
    return VisitRequestMapper.toNotices(notices, coordinations, number, size, total);
  }

  @Transactional
  public int markAllRead(StaffPrincipal principal) {
    return recordScope.member(principal) == null
        ? noticeRepository.markAllRead(principal.membershipId(), clock.instant())
        : noticeRepository.markManagedRead(principal.membershipId(), clock.instant());
  }

  @Transactional
  public void markRead(StaffPrincipal principal, Long noticeId) {
    VisitRequestNotice notice =
        (recordScope.member(principal) == null
                ? noticeRepository.findByIdAndRecipientMembershipId(
                    noticeId, principal.membershipId())
                : noticeRepository.findManagedById(noticeId, principal.membershipId()))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    notice.markRead(clock.instant());
  }
}
