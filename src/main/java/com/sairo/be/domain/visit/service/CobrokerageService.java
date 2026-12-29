package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.property.service.PropertyReferenceService;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.CobrokerageEventItem;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.CobrokerageEventsResponse;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.CobrokerageOfferItem;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.CobrokerageOfferPage;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.ReceivedCobrokerageOffer;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.ReceivedCobrokeragePage;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.SharedPropertyDeal;
import com.sairo.be.domain.visit.dto.response.CobrokerageResponses.SharedPropertyResponse;
import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.repository.ApplyGrantRepository;
import com.sairo.be.domain.visit.repository.ApplyGrantRepository.OfferAddressScope;
import com.sairo.be.domain.visit.repository.CobrokerageOfferRepository;
import com.sairo.be.domain.visit.repository.CobrokerageOfferRepository.EventRow;
import com.sairo.be.domain.visit.repository.CobrokerageOfferRepository.OfferInsert;
import com.sairo.be.domain.visit.repository.CobrokerageOfferRepository.OfferRow;
import com.sairo.be.domain.visit.repository.MembershipNameRepository;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class CobrokerageService {

  static final Duration RESPONSE_PERIOD = Duration.ofDays(14);
  static final String NOTIFICATION_TYPE = "COBROKERAGE";
  private static final String PRICE = "PRICE";
  private static final String ADDRESS_DETAIL = "ADDRESS_DETAIL";
  private static final Set<String> SHARE_ITEMS = Set.of(PRICE, ADDRESS_DETAIL);
  private static final Pattern PROVINCE =
      Pattern.compile(
          "(서울|부산|대구|인천|광주|대전|울산|세종|제주)(특별시|광역시|특별자치시|특별자치도|시|도)?"
              + "|(경기|강원|충북|충남|전북|전남|경북|경남|충청북|충청남|전라북|전라남|경상북|경상남)"
              + "(도|특별자치도)?");
  private static final Pattern DISTRICT = Pattern.compile("[가-힣]{1,6}[시군구]");
  private static final Set<String> CREATE_KEYS =
      Set.of("granteeOfficeId", "granteeMembershipId", "expiresAt", "shareItems");
  private static final Set<String> STATES =
      Set.of("PENDING", "ACCEPTED", "DECLINED", "CANCELLED", "EXPIRED", "ENDED");

  private final CobrokeragePolicy policy;
  private final ApprovalAccess access;
  private final ApplyGrantService grantService;
  private final ApplyGrantRepository grantRepository;
  private final CobrokerageOfferRepository offerRepository;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final PropertyReferenceService propertyReferences;
  private final MembershipNameRepository names;
  private final OfficeWriteRestriction writeRestriction;
  private final IdempotentRequests idempotentRequests;
  private final RequestRateLimiter rateLimiter;
  private final AdvisoryLock advisoryLock;
  private final NotificationPublisher notifications;
  private final Clock clock;

  public CobrokerageService(
      CobrokeragePolicy policy,
      ApprovalAccess access,
      ApplyGrantService grantService,
      ApplyGrantRepository grantRepository,
      CobrokerageOfferRepository offerRepository,
      PropertyAccessApprovalRepository approvalRepository,
      PropertyReferenceService propertyReferences,
      MembershipNameRepository names,
      OfficeWriteRestriction writeRestriction,
      IdempotentRequests idempotentRequests,
      RequestRateLimiter rateLimiter,
      AdvisoryLock advisoryLock,
      NotificationPublisher notifications,
      Clock clock) {
    this.policy = policy;
    this.access = access;
    this.grantService = grantService;
    this.grantRepository = grantRepository;
    this.offerRepository = offerRepository;
    this.approvalRepository = approvalRepository;
    this.propertyReferences = propertyReferences;
    this.names = names;
    this.writeRestriction = writeRestriction;
    this.idempotentRequests = idempotentRequests;
    this.rateLimiter = rateLimiter;
    this.advisoryLock = advisoryLock;
    this.notifications = notifications;
    this.clock = clock;
  }

  @Transactional
  public CobrokerageOfferItem offer(
      StaffPrincipal principal,
      Long propertyId,
      Long approvalId,
      String idempotencyKey,
      JsonNode body) {
    access.requireAgentOrOwner(principal);
    requireOpen();
    access.view(principal, propertyId, approvalId);
    rateLimiter.hit(ApplyGrantService.CREATE_USER_LIMIT, String.valueOf(principal.userId()));
    rateLimiter.hit(ApplyGrantService.CREATE_OFFICE_LIMIT, String.valueOf(principal.officeId()));
    return idempotentRequests.execute(
        principal,
        "cobrokerage-offer:" + approvalId,
        idempotencyKey,
        body,
        CobrokerageOfferItem.class,
        () -> offerOnce(principal, propertyId, approvalId, body));
  }

  private CobrokerageOfferItem offerOnce(
      StaffPrincipal principal, Long propertyId, Long approvalId, JsonNode body) {
    CustomerInput.requireObject(body, CREATE_KEYS);
    Long granteeOfficeId = CustomerInput.requiredLong(body, "granteeOfficeId");
    Long granteeMembershipId = CustomerInput.optionalLong(body, "granteeMembershipId");
    OffsetDateTime expiresInput = CustomerInput.optionalDateTime(body, "expiresAt");
    Set<String> shareItems = parseShareItems(body);
    PropertyAccessApproval approval = access.lock(principal, propertyId, approvalId);
    if (writeRestriction.businessDataWriteBlocked(principal.officeId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Instant now = now();
    if (!usable(approval, now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant expiresAt =
        expiresInput == null ? null : expiresInput.toInstant().truncatedTo(ChronoUnit.MICROS);
    if (expiresAt != null
        && (!expiresAt.isAfter(now) || expiresAt.isAfter(approval.getValidUntil()))) {
      throw CustomerInput.invalid(
          "expiresAt", FieldErrorCode.OUT_OF_RANGE, "현재 이후이고 출입승인 유효 종료 이하여야 합니다.");
    }
    grantService.requireGrantable(
        approvalId, principal.officeId(), granteeOfficeId, granteeMembershipId, now);
    closeStaleOffers(approvalId, granteeOfficeId, granteeMembershipId, now);
    Long offerId =
        offerRepository.insert(
            new OfferInsert(
                approvalId,
                propertyId,
                principal.officeId(),
                granteeOfficeId,
                granteeMembershipId,
                principal.membershipId(),
                shareItems.contains(PRICE),
                shareItems.contains(ADDRESS_DETAIL),
                now,
                respondBy(now, approval.getValidUntil(), expiresAt),
                expiresAt));
    offerRepository.recordEvent(offerId, "OFFERED", "OWNER", principal.membershipId(), now);
    notifyGrantee(granteeOfficeId, granteeMembershipId);
    return ownerItem(offerRepository.find(offerId, now).orElseThrow());
  }

  private void closeStaleOffers(
      Long approvalId, Long granteeOfficeId, Long granteeMembershipId, Instant now) {
    for (OfferRow pending : offerRepository.pendingFor(approvalId, granteeOfficeId, now)) {
      boolean sameTarget = Objects.equals(pending.granteeMembershipId(), granteeMembershipId);
      if ("PENDING".equals(pending.state())) {
        if (sameTarget || pending.granteeMembershipId() == null) {
          throw new BusinessException(ErrorCode.APPLY_GRANT_DUPLICATE_ACTIVE);
        }
      } else if (sameTarget) {
        offerRepository.close(pending.id(), "EXPIRED");
        offerRepository.recordEvent(pending.id(), "EXPIRED", "SYSTEM", null, now);
      }
    }
  }

  @Transactional(readOnly = true)
  public CobrokerageOfferPage offers(
      StaffPrincipal principal, Long propertyId, Long approvalId, PageQuery page) {
    access.requireAgentOrOwner(principal);
    access.view(principal, propertyId, approvalId);
    if (!policy.acceptanceRequired()) {
      return new CobrokerageOfferPage(false, List.of(), page.page(), page.size(), false);
    }
    List<OfferRow> rows =
        offerRepository.pageByApproval(
            approvalId, clock.instant(), page.size() + 1, (long) page.page() * page.size());
    Map<Long, String> memberNames =
        names.displayNames(
            rows.stream().map(OfferRow::offeredByMembershipId).collect(Collectors.toSet()));
    return new CobrokerageOfferPage(
        true,
        rows.stream().limit(page.size()).map(row -> ownerItem(row, memberNames)).toList(),
        page.page(),
        page.size(),
        rows.size() > page.size());
  }

  @Transactional
  public CobrokerageOfferItem cancel(
      StaffPrincipal principal, Long propertyId, Long approvalId, Long offerId) {
    access.requireAgentOrOwner(principal);
    access.lock(principal, propertyId, approvalId);
    Instant now = now();
    OfferRow row = lockedOffer(offerId, now);
    if (!row.approvalId().equals(approvalId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if ("CANCELLED".equals(row.state())) {
      return ownerItem(row);
    }
    if (!"PENDING".equals(row.state())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    offerRepository.close(offerId, "CANCELLED");
    offerRepository.recordEvent(offerId, "CANCELLED", "OWNER", principal.membershipId(), now);
    return ownerItem(offerRepository.find(offerId, now).orElseThrow());
  }

  @Transactional(readOnly = true)
  public CobrokerageEventsResponse events(
      StaffPrincipal principal, Long propertyId, Long approvalId, Long offerId) {
    access.requireAgentOrOwner(principal);
    access.view(principal, propertyId, approvalId);
    offerRepository
        .find(offerId, clock.instant())
        .filter(row -> row.approvalId().equals(approvalId))
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    List<EventRow> rows = offerRepository.events(offerId);
    Map<Long, String> memberNames =
        names.displayNames(
            rows.stream()
                .filter(row -> "OWNER".equals(row.side()))
                .map(EventRow::actorId)
                .collect(Collectors.toSet()));
    return new CobrokerageEventsResponse(
        rows.stream()
            .map(
                row ->
                    new CobrokerageEventItem(
                        row.eventType(),
                        row.side(),
                        "OWNER".equals(row.side()) ? memberNames.get(row.actorId()) : null,
                        TimeRules.toDisplayOffset(row.occurredAt())))
            .toList());
  }

  @Transactional(readOnly = true)
  public ReceivedCobrokeragePage received(StaffPrincipal principal, String state, PageQuery page) {
    access.requireAgentOrOwner(principal);
    String filter = state == null || state.isBlank() ? null : state.strip();
    if (filter != null && !STATES.contains(filter)) {
      throw CustomerInput.invalid("state", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 state 값입니다.");
    }
    if (!policy.acceptanceRequired()) {
      return new ReceivedCobrokeragePage(false, List.of(), page.page(), page.size(), false);
    }
    List<OfferRow> rows =
        offerRepository.pageReceived(
            principal.officeId(),
            principal.membershipId(),
            filter,
            clock.instant(),
            page.size() + 1,
            (long) page.page() * page.size());
    return new ReceivedCobrokeragePage(
        true,
        rows.stream().limit(page.size()).map(row -> receivedItem(principal, row)).toList(),
        page.page(),
        page.size(),
        rows.size() > page.size());
  }

  @Transactional
  public ReceivedCobrokerageOffer accept(StaffPrincipal principal, Long offerId) {
    OfferRow preview = respondable(principal, offerId);
    requireOpen();
    advisoryLock.lockForTransaction(ApprovalAccess.lockKey(preview.approvalId()));
    Instant now = now();
    OfferRow row = lockedOffer(offerId, now);
    if ("ACCEPTED".equals(row.state())) {
      return receivedItem(principal, row);
    }
    if (writeRestriction.businessDataWriteBlocked(principal.officeId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    requireAcceptable(row, now);
    Long grantId =
        grantService.issue(
            row.approvalId(),
            row.propertyId(),
            row.ownerOfficeId(),
            row.granteeOfficeId(),
            row.granteeMembershipId(),
            row.offeredByMembershipId(),
            row.expiresAt(),
            row.shareAddressDetail() ? OfferAddressScope.SHARED : OfferAddressScope.HIDDEN,
            now);
    offerRepository.accept(offerId, grantId, principal.membershipId(), now);
    offerRepository.recordEvent(offerId, "ACCEPTED", "GRANTEE", principal.membershipId(), now);
    notifyOwner(row, "상대 사무소가 공동중개 제안을 수락했습니다.");
    return receivedItem(principal, offerRepository.find(offerId, now).orElseThrow());
  }

  private void requireAcceptable(OfferRow row, Instant now) {
    boolean approvalUsable =
        approvalRepository
            .findForUpdateById(row.approvalId())
            .filter(approval -> usable(approval, now))
            .isPresent();
    boolean propertyOpen =
        propertyReferences
            .find(row.propertyId())
            .filter(property -> !property.archived())
            .isPresent();
    if (!"PENDING".equals(row.state())
        || !approvalUsable
        || !propertyOpen
        || (row.expiresAt() != null && !row.expiresAt().isAfter(now))
        || writeRestriction.businessDataWriteBlocked(row.ownerOfficeId())
        || !grantRepository.isApprovedBroker(row.offeredByMembershipId(), row.ownerOfficeId())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  @Transactional
  public ReceivedCobrokerageOffer decline(StaffPrincipal principal, Long offerId) {
    respondable(principal, offerId);
    Instant now = now();
    OfferRow row = lockedOffer(offerId, now);
    if ("DECLINED".equals(row.state())) {
      return receivedItem(principal, row);
    }
    if (!"PENDING".equals(row.state())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    offerRepository.decline(offerId, principal.membershipId(), now);
    offerRepository.recordEvent(offerId, "DECLINED", "GRANTEE", principal.membershipId(), now);
    notifyOwner(row, "상대 사무소가 공동중개 제안을 거절했습니다.");
    return receivedItem(principal, offerRepository.find(offerId, now).orElseThrow());
  }

  @Transactional
  public ReceivedCobrokerageOffer withdraw(StaffPrincipal principal, Long offerId) {
    OfferRow preview = respondable(principal, offerId);
    Set<Long> offices =
        grantService.lockOffices(preview.approvalId(), preview.grantId(), principal.officeId());
    advisoryLock.lockForTransaction(ApprovalAccess.lockKey(preview.approvalId()));
    Instant now = now();
    OfferRow row = lockedOffer(offerId, now);
    if ("ENDED".equals(row.state())) {
      return receivedItem(principal, row);
    }
    if (!"ACCEPTED".equals(row.state())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    grantService.endByGrantee(offices, row.approvalId(), row.grantId(), now);
    offerRepository.recordEvent(offerId, "WITHDRAWN", "GRANTEE", principal.membershipId(), now);
    notifyOwner(row, "상대 사무소가 공동중개를 끝냈습니다.");
    return receivedItem(principal, offerRepository.find(offerId, now).orElseThrow());
  }

  @Transactional(readOnly = true)
  public SharedPropertyResponse sharedProperty(StaffPrincipal principal, Long offerId) {
    OfferRow row = receivedOffer(principal, offerId);
    requireOpen();
    if (!"ACCEPTED".equals(row.state())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    return new SharedPropertyResponse(
        row.id(),
        row.propertyId(),
        row.ownerOfficeName(),
        row.propertyName(),
        row.propertyAddress() == null ? "" : row.propertyAddress(),
        row.categoryName(),
        shareItems(row),
        row.shareAddressDetail() ? row.propertyAddressDetail() : null,
        offerRepository.activeDeals(row.propertyId()).stream()
            .map(
                deal ->
                    new SharedPropertyDeal(
                        deal.dealType(),
                        row.sharePrice() ? deal.salePrice() : null,
                        row.sharePrice() ? deal.deposit() : null,
                        row.sharePrice() ? deal.monthlyRent() : null))
            .toList());
  }

  private void requireOpen() {
    if (!policy.acceptanceRequired()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private OfferRow lockedOffer(Long offerId, Instant now) {
    if (!offerRepository.lock(offerId)) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    return offerRepository.find(offerId, now).orElseThrow();
  }

  private OfferRow receivedOffer(StaffPrincipal principal, Long offerId) {
    access.requireAgentOrOwner(principal);
    return offerRepository
        .find(offerId, clock.instant())
        .filter(row -> row.granteeOfficeId().equals(principal.officeId()))
        .filter(
            row ->
                row.granteeMembershipId() == null
                    || row.granteeMembershipId().equals(principal.membershipId()))
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private OfferRow respondable(StaffPrincipal principal, Long offerId) {
    OfferRow row = receivedOffer(principal, offerId);
    if (!canRespond(principal, row)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return row;
  }

  private static boolean canRespond(StaffPrincipal principal, OfferRow row) {
    return row.granteeMembershipId() == null
        ? principal.role() == StaffRole.OWNER
        : row.granteeMembershipId().equals(principal.membershipId());
  }

  private static boolean usable(PropertyAccessApproval approval, Instant now) {
    return approval.isPrimary() && !approval.isRevoked() && approval.getValidUntil().isAfter(now);
  }

  private static Instant respondBy(Instant now, Instant approvalEnd, Instant expiresAt) {
    Instant value = now.plus(RESPONSE_PERIOD);
    if (approvalEnd.isBefore(value)) {
      value = approvalEnd;
    }
    return expiresAt != null && expiresAt.isBefore(value) ? expiresAt : value;
  }

  private void notifyGrantee(Long officeId, Long membershipId) {
    Notice notice =
        new Notice(
            officeId,
            null,
            NOTIFICATION_TYPE,
            "다른 사무소가 공동중개를 제안했습니다. 받은 제안을 확인해 주세요.",
            "NONE",
            null);
    if (membershipId == null) {
      notifications.publishToOwners(officeId, notice);
    } else {
      notifications.publishToMembership(membershipId, notice);
    }
  }

  private void notifyOwner(OfferRow row, String message) {
    if (!grantRepository.isApprovedBroker(row.offeredByMembershipId(), row.ownerOfficeId())) {
      return;
    }
    notifications.publishToMembership(
        row.offeredByMembershipId(),
        new Notice(
            row.ownerOfficeId(), null, NOTIFICATION_TYPE, message, "PROPERTY", row.propertyId()));
  }

  private CobrokerageOfferItem ownerItem(OfferRow row) {
    return ownerItem(row, names.displayNames(Set.of(row.offeredByMembershipId())));
  }

  private static CobrokerageOfferItem ownerItem(OfferRow row, Map<Long, String> memberNames) {
    return new CobrokerageOfferItem(
        row.id(),
        row.state(),
        row.granteeOfficeId(),
        row.granteeOfficeName(),
        scope(row),
        shareItems(row),
        memberNames.get(row.offeredByMembershipId()),
        TimeRules.toDisplayOffset(row.offeredAt()),
        TimeRules.toDisplayOffset(row.respondBy()),
        TimeRules.toDisplayOffset(row.expiresAt()),
        TimeRules.toDisplayOffset(row.respondedAt()),
        row.grantId());
  }

  private static ReceivedCobrokerageOffer receivedItem(StaffPrincipal principal, OfferRow row) {
    boolean accepted = "ACCEPTED".equals(row.state());
    return new ReceivedCobrokerageOffer(
        row.id(),
        row.state(),
        row.ownerOfficeName(),
        region(row.propertyAddress()),
        row.categoryName(),
        row.dealTypes(),
        scope(row),
        shareItems(row),
        TimeRules.toDisplayOffset(row.offeredAt()),
        TimeRules.toDisplayOffset(row.respondBy()),
        TimeRules.toDisplayOffset(row.expiresAt()),
        canRespond(principal, row),
        accepted ? row.grantId() : null,
        accepted ? row.propertyId() : null);
  }

  private static String scope(OfferRow row) {
    return row.granteeMembershipId() == null ? "OFFICE" : "MEMBER";
  }

  private static String region(String address) {
    if (address == null || address.isBlank()) {
      return "";
    }
    String[] parts = address.strip().split("\\s+");
    if (!PROVINCE.matcher(parts[0]).matches()) {
      return "";
    }
    return parts.length > 1 && DISTRICT.matcher(parts[1]).matches()
        ? parts[0] + " " + parts[1]
        : parts[0];
  }

  private static List<String> shareItems(OfferRow row) {
    List<String> items = new ArrayList<>();
    if (row.sharePrice()) {
      items.add(PRICE);
    }
    if (row.shareAddressDetail()) {
      items.add(ADDRESS_DETAIL);
    }
    return items;
  }

  private static Set<String> parseShareItems(JsonNode body) {
    JsonNode node = body.get("shareItems");
    if (node == null || !node.isArray()) {
      throw CustomerInput.invalid("shareItems", FieldErrorCode.REQUIRED, "공유할 항목을 배열로 보냅니다.");
    }
    Set<String> items = new LinkedHashSet<>();
    for (JsonNode element : node) {
      if (!element.isString() || !SHARE_ITEMS.contains(element.asString())) {
        throw CustomerInput.invalid("shareItems", FieldErrorCode.NOT_ALLOWED, "공유할 수 없는 항목입니다.");
      }
      items.add(element.asString());
    }
    return items;
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
