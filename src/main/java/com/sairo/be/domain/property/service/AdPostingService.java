package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.request.AdRequests.AdConfirmRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdInflowRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdPostedRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdProfileRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdReconfirmRequest;
import com.sairo.be.domain.property.dto.request.AdRequests.AdWithdrawRequest;
import com.sairo.be.domain.property.dto.response.AdResponses.AdContentView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdExportView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdInflowListView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdInflowView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPostingDetailView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPostingEventView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPostingListView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPostingView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdPreviewView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdProfileEnvelope;
import com.sairo.be.domain.property.dto.response.AdResponses.AdProfileView;
import com.sairo.be.domain.property.entity.AdTypes.AdAttention;
import com.sairo.be.domain.property.entity.AdTypes.AdEventAction;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceItem;
import com.sairo.be.domain.property.entity.AdTypes.AdRegistryNote;
import com.sairo.be.domain.property.entity.AdTypes.AdState;
import com.sairo.be.domain.property.entity.DealType;
import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.repository.AdChannelRepository;
import com.sairo.be.domain.property.repository.AdChannelRepository.ChannelRow;
import com.sairo.be.domain.property.repository.AdFactRepository;
import com.sairo.be.domain.property.repository.AdFactRepository.AdFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.StoredProfile;
import com.sairo.be.domain.property.repository.AdPostingRepository;
import com.sairo.be.domain.property.repository.AdPostingRepository.InflowRow;
import com.sairo.be.domain.property.repository.AdPostingRepository.PostingFilter;
import com.sairo.be.domain.property.repository.AdPostingRepository.PostingRow;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Service
public class AdPostingService {

  private static final int EVENT_LIMIT = 50;
  private static final int REF_MAX = 100;
  private static final String DUPLICATE_ADDRESS = "DUPLICATE_ADDRESS";

  private record Evaluation(AdContentView content, List<String> blockers, List<String> notices) {}

  private final AdSettings settings;
  private final AdFactRepository facts;
  private final AdChannelRepository channels;
  private final AdPostingRepository postings;
  private final AdSyncService sync;
  private final PropertyGuard guard;
  private final IdempotentRequests idempotentRequests;
  private final ObjectMapper objectMapper;
  private final Clock clock;

  public AdPostingService(
      AdSettings settings,
      AdFactRepository facts,
      AdChannelRepository channels,
      AdPostingRepository postings,
      AdSyncService sync,
      PropertyGuard guard,
      IdempotentRequests idempotentRequests,
      ObjectMapper objectMapper,
      Clock clock) {
    this.settings = settings;
    this.facts = facts;
    this.channels = channels;
    this.postings = postings;
    this.sync = sync;
    this.guard = guard;
    this.idempotentRequests = idempotentRequests;
    this.objectMapper = objectMapper;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public AdProfileEnvelope profile(StaffPrincipal principal, Long propertyId) {
    settings.requireEnabled();
    return envelope(propertyId, requireFacts(principal, propertyId).profile());
  }

  @Transactional
  public AdProfileEnvelope saveProfile(
      StaffPrincipal principal, Long propertyId, AdProfileRequest request, String ifMatch) {
    settings.requireEnabled();
    guard.requireNotArchived(guard.lockProperty(principal.officeId(), propertyId));
    AdFacts current = requireFacts(principal, propertyId);
    AdInput.requireVersion(current.profile() == null ? null : current.profile().version(), ifMatch);
    AdProfileView view =
        new AdProfileView(
            request.kind(),
            publicText(current, "headline", request.headline(), 100),
            publicText(current, "body", request.body(), 2000),
            publicText(current, "location", request.location(), 200),
            Boolean.TRUE.equals(request.lotHiddenByClient()),
            publicText(current, "usage", request.usage(), 50),
            request.registryNote() == null ? AdRegistryNote.NONE : request.registryNote(),
            nonZeroFloor(request.floor()),
            request.floorBand(),
            request.totalFloors(),
            request.approvalKind(),
            request.approvalDate(),
            request.direction(),
            request.directionBasis(),
            request.rooms(),
            request.bathrooms(),
            Boolean.TRUE.equals(request.immediateMoveIn()),
            request.parkingTotal(),
            request.parkingPerHousehold(),
            request.maintenanceType(),
            maintenanceItems(request.maintenanceItems()),
            Boolean.TRUE.equals(request.maintenanceUnverified()));
    facts.saveProfile(
        principal.officeId(), propertyId, view, principal.membershipId(), clock.instant());
    sync.propertyChanged(principal.officeId(), propertyId);
    return envelope(propertyId, facts.profile(principal.officeId(), propertyId).orElseThrow());
  }

  @Transactional(readOnly = true)
  public AdPreviewView preview(
      StaffPrincipal principal, Long propertyId, String dealTypeText, Long channelId) {
    settings.requireEnabled();
    DealType dealType = AdInput.enumValue("dealType", DealType.class, dealTypeText);
    AdFacts current = requireFacts(principal, propertyId);
    ChannelRow channel = channelId == null ? null : requireChannel(principal, channelId);
    Evaluation evaluation = evaluate(current, dealType, channelId);
    return new AdPreviewView(
        evaluation.blockers().isEmpty(),
        evaluation.blockers(),
        evaluation.notices(),
        evaluation.content(),
        channel == null ? null : AdRenderer.text(channel.format(), evaluation.content()),
        channel == null ? null : postings.findLive(channelId, propertyId, dealType).orElse(null),
        AdContent.token(evaluation.content()));
  }

  @Transactional
  public AdPostingView confirm(
      StaffPrincipal principal, AdConfirmRequest request, String idempotencyKey) {
    settings.requireEnabled();
    return idempotentRequests.execute(
        principal,
        "POST /api/ad-postings",
        idempotencyKey,
        objectMapper.valueToTree(request),
        AdPostingView.class,
        () -> create(principal, request));
  }

  private AdPostingView create(StaffPrincipal principal, AdConfirmRequest request) {
    Property property = guard.lockProperty(principal.officeId(), request.propertyId());
    guard.requireNotArchived(property);
    requireManager(principal, property);
    requireActive(requireChannel(principal, request.channelId()));
    postings
        .findLive(request.channelId(), request.propertyId(), request.dealType())
        .ifPresent(
            existing -> {
              throw BusinessException.withDetails(
                  ErrorCode.AD_POSTING_DUPLICATED, Map.of("postingId", existing));
            });
    AdContentView content =
        confirmable(
            requireFacts(principal, request.propertyId()),
            request.dealType(),
            request.channelId(),
            request.previewToken(),
            request.acknowledged());
    Instant now = now();
    Long id =
        postings.insert(
            principal.officeId(),
            request.channelId(),
            request.propertyId(),
            request.dealType(),
            content,
            principal.membershipId(),
            now);
    event(principal, id, AdEventAction.CONFIRMED, now);
    return view(requirePosting(principal, id));
  }

  @Transactional
  public AdPostingView reconfirm(
      StaffPrincipal principal, Long postingId, AdReconfirmRequest request, String ifMatch) {
    PostingRow posting = lock(principal, postingId, ifMatch, true);
    AdContentView content =
        confirmable(
            requireFacts(principal, posting.propertyId()),
            posting.dealType(),
            posting.channelId(),
            request.previewToken(),
            request.acknowledged());
    Instant now = now();
    postings.reconfirm(postingId, content, principal.membershipId(), now);
    event(principal, postingId, AdEventAction.RECONFIRMED, now);
    return synced(principal, posting);
  }

  @Transactional
  public AdExportView export(StaffPrincipal principal, Long postingId, String ifMatch) {
    PostingRow posting = lock(principal, postingId, ifMatch, false);
    ChannelRow channel = requireChannel(principal, posting.channelId());
    requireActive(channel);
    AdFacts current = requireFacts(principal, posting.propertyId());
    List<String> blockers =
        new ArrayList<>(evaluate(current, posting.dealType(), posting.channelId()).blockers());
    blockers.addAll(staleReasons(posting, current));
    if (!blockers.isEmpty()) {
      throw blocked(blockers, List.of());
    }
    Instant now = now();
    postings.exported(postingId, now);
    event(principal, postingId, AdEventAction.EXPORTED, now);
    AdPostingView view = synced(principal, posting);
    return new AdExportView(
        view,
        channel.format().name(),
        AdRenderer.text(channel.format(), posting.confirmedContent()),
        "ad-" + postingId + "." + AdRenderer.extension(channel.format()),
        AdRenderer.mediaType(channel.format()),
        AdRenderer.file(channel.format(), posting.confirmedContent()));
  }

  @Transactional
  public AdPostingView recordPosted(
      StaffPrincipal principal, Long postingId, AdPostedRequest request, String ifMatch) {
    PostingRow posting = lock(principal, postingId, ifMatch, false);
    if (posting.exportedContent() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = now();
    postings.posted(
        postingId,
        AdInput.pastOrNow("postedAt", request.postedAt(), posting.exportedAt(), now),
        AdInput.url("externalUrl", request.externalUrl()),
        request.externalRef() == null || request.externalRef().isBlank()
            ? null
            : InputRules.requireText("externalRef", request.externalRef(), 1, REF_MAX),
        now);
    event(principal, postingId, AdEventAction.POSTED, now);
    return synced(principal, posting);
  }

  @Transactional
  public AdPostingView recordWithdrawn(
      StaffPrincipal principal, Long postingId, AdWithdrawRequest request, String ifMatch) {
    PostingRow posting = lock(principal, postingId, ifMatch, false);
    if (posting.exportedContent() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = now();
    Instant since = posting.postedAt() == null ? posting.exportedAt() : posting.postedAt();
    postings.withdrawn(
        postingId,
        AdInput.pastOrNow("withdrawnAt", request.withdrawnAt(), since, now),
        request.reason(),
        now);
    return closed(principal, posting, AdEventAction.WITHDRAWN, now);
  }

  @Transactional
  public AdPostingView cancel(StaffPrincipal principal, Long postingId, String ifMatch) {
    PostingRow posting = lock(principal, postingId, ifMatch, false);
    if (posting.liveContent() != null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = now();
    postings.cancelled(postingId, now);
    return closed(principal, posting, AdEventAction.CANCELLED, now);
  }

  @Transactional(readOnly = true)
  public AdPostingListView list(
      StaffPrincipal principal,
      Long propertyId,
      Long channelId,
      String state,
      String attention,
      Long cursor,
      int size) {
    settings.requireEnabled();
    List<PostingRow> rows =
        postings.list(
            new PostingFilter(
                principal.officeId(),
                propertyId,
                channelId,
                AdInput.enumValue("state", AdState.class, state),
                AdInput.enumValue("attention", AdAttention.class, attention),
                cursor),
            size + 1);
    boolean more = rows.size() > size;
    List<PostingRow> page = more ? rows.subList(0, size) : rows;
    return new AdPostingListView(
        page.stream().map(AdPostingService::view).toList(), more ? page.getLast().id() : null);
  }

  @Transactional(readOnly = true)
  public AdPostingDetailView detail(StaffPrincipal principal, Long postingId) {
    settings.requireEnabled();
    PostingRow posting = requirePosting(principal, postingId);
    AdFacts current = requireFacts(principal, posting.propertyId());
    boolean open = posting.state().open();
    Evaluation evaluation = evaluate(current, posting.dealType(), posting.channelId());
    return new AdPostingDetailView(
        view(posting),
        posting.confirmedContent(),
        open && !staleReasons(posting, current).isEmpty(),
        open ? evaluation.blockers() : List.of(),
        open ? evaluation.notices() : List.of(),
        open ? AdContent.token(evaluation.content()) : null,
        postings.events(postingId, EVENT_LIMIT).stream()
            .map(
                event ->
                    new AdPostingEventView(
                        event.action(), event.membershipId(), offset(event.createdAt())))
            .toList());
  }

  @Transactional
  public AdInflowView addInflow(
      StaffPrincipal principal, Long postingId, AdInflowRequest request, String idempotencyKey) {
    settings.requireEnabled();
    return idempotentRequests.execute(
        principal,
        "POST /api/ad-postings/" + postingId + "/inflows",
        idempotencyKey,
        objectMapper.valueToTree(request),
        AdInflowView.class,
        () -> insertInflow(principal, postingId, request));
  }

  private AdInflowView insertInflow(
      StaffPrincipal principal, Long postingId, AdInflowRequest request) {
    PostingRow posting = requirePosting(principal, postingId);
    if (posting.liveContent() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (request.customerId() != null
        && !postings.activeCustomer(principal.officeId(), request.customerId())) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    Instant now = now();
    AdInput.pastOrToday(
        "receivedOn",
        request.receivedOn(),
        TimeRules.displayDate(
            posting.confirmedAt().isBefore(posting.postedAt())
                ? posting.confirmedAt()
                : posting.postedAt()),
        now);
    Long id =
        postings.insertInflow(
            posting, request.receivedOn(), request.customerId(), principal.membershipId(), now);
    return new AdInflowView(
        id, request.receivedOn(), request.customerId(), principal.membershipId());
  }

  @Transactional(readOnly = true)
  public AdInflowListView inflows(StaffPrincipal principal, Long postingId, Long cursor, int size) {
    settings.requireEnabled();
    requirePosting(principal, postingId);
    List<InflowRow> rows = postings.inflows(postingId, cursor, size + 1);
    boolean more = rows.size() > size;
    List<InflowRow> page = more ? rows.subList(0, size) : rows;
    return new AdInflowListView(
        page.stream()
            .map(
                row ->
                    new AdInflowView(
                        row.id(), row.receivedOn(), row.customerId(), row.recordedByMembershipId()))
            .toList(),
        more ? page.getLast().id() : null);
  }

  @Transactional
  public void deleteInflow(StaffPrincipal principal, Long postingId, Long inflowId) {
    settings.requireEnabled();
    Long recorder =
        postings
            .inflowRecorder(principal.officeId(), postingId, inflowId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (principal.role() != StaffRole.OWNER && !recorder.equals(principal.membershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    postings.deleteInflow(inflowId);
  }

  private Evaluation evaluate(AdFacts current, DealType dealType, Long channelId) {
    AdContentBuilder.Draft draft =
        AdContentBuilder.build(current, dealType, TimeRules.displayDate(clock.instant()));
    List<String> notices = new ArrayList<>(AdContentBuilder.ownNotices(current));
    if (channelId != null
        && postings.sameAddressLive(
            current.property().officeId(), channelId, current.property().id(), dealType)) {
      notices.add(DUPLICATE_ADDRESS);
    }
    return new Evaluation(draft.content(), draft.blockers(), List.copyOf(notices));
  }

  private AdContentView confirmable(
      AdFacts current,
      DealType dealType,
      Long channelId,
      String previewToken,
      List<String> acknowledged) {
    Evaluation evaluation = evaluate(current, dealType, channelId);
    List<String> blockers = new ArrayList<>(evaluation.blockers());
    if (!AdContent.token(evaluation.content()).equals(previewToken)) {
      blockers.add("CONTENT_CHANGED");
    }
    if (acknowledged == null
        ? !evaluation.notices().isEmpty()
        : !acknowledged.containsAll(evaluation.notices())) {
      blockers.add("ACKNOWLEDGE_REQUIRED");
    }
    if (!blockers.isEmpty()) {
      throw blocked(blockers, evaluation.notices());
    }
    return evaluation.content();
  }

  private List<String> staleReasons(PostingRow posting, AdFacts current) {
    List<String> reasons = new ArrayList<>();
    AdContentView content =
        AdContentBuilder.build(current, posting.dealType(), TimeRules.displayDate(clock.instant()))
            .content();
    if (!AdContent.changedKeys(posting.confirmedContent(), content).isEmpty()) {
      reasons.add("CONTENT_CHANGED");
    }
    if (!posting.confirmedByMembershipId().equals(current.property().managingMembershipId())) {
      reasons.add("MANAGER_CHANGED");
    }
    return reasons;
  }

  private PostingRow lock(
      StaffPrincipal principal, Long postingId, String ifMatch, boolean managerOnly) {
    settings.requireEnabled();
    Long propertyId = requirePosting(principal, postingId).propertyId();
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    if (managerOnly || principal.role() != StaffRole.OWNER) {
      requireManager(principal, property);
    }
    PostingRow posting = requirePosting(principal, postingId);
    AdInput.requireVersion(posting.version(), ifMatch);
    if (!posting.state().open()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return posting;
  }

  private AdPostingView synced(StaffPrincipal principal, PostingRow posting) {
    sync.propertyChanged(principal.officeId(), posting.propertyId());
    return view(requirePosting(principal, posting.id()));
  }

  private AdPostingView closed(
      StaffPrincipal principal, PostingRow posting, AdEventAction action, Instant now) {
    event(principal, posting.id(), action, now);
    sync.closeTask(posting);
    return view(requirePosting(principal, posting.id()));
  }

  private AdFacts requireFacts(StaffPrincipal principal, Long propertyId) {
    return facts
        .find(principal.officeId(), propertyId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private ChannelRow requireChannel(StaffPrincipal principal, Long channelId) {
    return channels
        .find(principal.officeId(), channelId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private PostingRow requirePosting(StaffPrincipal principal, Long postingId) {
    return postings
        .find(principal.officeId(), postingId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private static void requireActive(ChannelRow channel) {
    if (!channel.active()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static void requireManager(StaffPrincipal principal, Property property) {
    if (!principal.membershipId().equals(property.getManagingMembershipId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private static BusinessException blocked(List<String> blockers, List<String> notices) {
    return BusinessException.withDetails(
        ErrorCode.AD_EXPORT_BLOCKED, Map.of("blockers", List.copyOf(blockers), "notices", notices));
  }

  private void event(StaffPrincipal principal, Long postingId, AdEventAction action, Instant now) {
    postings.event(principal.officeId(), postingId, action, principal.membershipId(), now);
  }

  private static String publicText(AdFacts current, String field, String value, int max) {
    if (value == null || value.isBlank()) {
      if ("headline".equals(field) || "location".equals(field)) {
        throw AdInput.invalid(field, FieldErrorCode.REQUIRED, "필수 입력입니다.");
      }
      return null;
    }
    String text = InputRules.requireText(field, value, 1, max);
    String violation = AdPrivateText.violation(text, current);
    if (violation != null) {
      throw AdInput.invalid(field, FieldErrorCode.NOT_ALLOWED, violation);
    }
    return text;
  }

  private static Integer nonZeroFloor(Integer floor) {
    if (floor != null && floor == 0) {
      throw AdInput.invalid("floor", FieldErrorCode.OUT_OF_RANGE, "0층은 적을 수 없습니다.");
    }
    return floor;
  }

  private static Map<AdMaintenanceItem, Long> maintenanceItems(Map<AdMaintenanceItem, Long> given) {
    Map<AdMaintenanceItem, Long> items = new EnumMap<>(AdMaintenanceItem.class);
    if (given != null) {
      given.forEach(
          (item, amount) -> {
            if (amount != null) {
              InputRules.requireNonNegativeAmount("maintenanceItems", amount);
            }
            items.put(item, amount);
          });
    }
    return items;
  }

  private static AdProfileEnvelope envelope(Long propertyId, StoredProfile profile) {
    return profile == null
        ? new AdProfileEnvelope(propertyId, 0, null)
        : new AdProfileEnvelope(propertyId, profile.version(), profile.view());
  }

  private static AdPostingView view(PostingRow row) {
    return new AdPostingView(
        row.id(),
        row.propertyId(),
        row.propertyName(),
        row.channelId(),
        row.channelName(),
        row.dealType().name(),
        row.state().name(),
        row.attention().name(),
        row.attentionReasons(),
        row.confirmedByMembershipId(),
        offset(row.confirmedAt()),
        offset(row.exportedAt()),
        offset(row.postedAt()),
        row.externalUrl(),
        row.externalRef(),
        offset(row.withdrawnAt()),
        row.withdrawReason() == null ? null : row.withdrawReason().name(),
        row.version());
  }

  private static OffsetDateTime offset(Instant value) {
    return value == null ? null : TimeRules.toDisplayOffset(value);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
