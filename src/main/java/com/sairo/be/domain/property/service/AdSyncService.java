package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.AdResponses.AdContentView;
import com.sairo.be.domain.property.entity.AdTypes.AdAttention;
import com.sairo.be.domain.property.entity.AdTypes.AdEventAction;
import com.sairo.be.domain.property.repository.AdFactRepository;
import com.sairo.be.domain.property.repository.AdFactRepository.AdFacts;
import com.sairo.be.domain.property.repository.AdPostingRepository;
import com.sairo.be.domain.property.repository.AdPostingRepository.PostingRow;
import com.sairo.be.domain.property.repository.AdPostingRepository.PropertyKey;
import com.sairo.be.global.port.AdWorkTasks;
import com.sairo.be.global.port.PropertyAdHooks;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 올린 광고의 내용과 지금 매물 상태를 견주어 고칠 광고와 내릴 광고를 담당자 업무로 알린다. */
@Profile("!migrate")
@Service
public class AdSyncService implements PropertyAdHooks {

  static final String TAKE_DOWN_PREFIX = "광고 내려야 함 · ";
  static final String FIX_PREFIX = "광고 고쳐야 함 · ";
  private static final Duration CHECK_INTERVAL = Duration.ofHours(1);
  private static final int CHECK_LIMIT = 200;

  private final AdSettings settings;
  private final AdFactRepository facts;
  private final AdPostingRepository postings;
  private final PropertyGuard guard;
  private final AdWorkTasks tasks;
  private final Clock clock;

  public AdSyncService(
      AdSettings settings,
      AdFactRepository facts,
      AdPostingRepository postings,
      PropertyGuard guard,
      AdWorkTasks tasks,
      Clock clock) {
    this.settings = settings;
    this.facts = facts;
    this.postings = postings;
    this.guard = guard;
    this.tasks = tasks;
    this.clock = clock;
  }

  @Override
  @Transactional
  public void propertyChanged(Long officeId, Long propertyId) {
    if (!settings.enabled() || !postings.hasLive(propertyId)) {
      return;
    }
    guard.lockProperty(officeId, propertyId);
    AdFacts current = facts.find(officeId, propertyId).orElseThrow();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Long assignee = assignee(current);
    for (PostingRow posting : postings.lockLive(propertyId)) {
      apply(posting, current, assignee, now);
    }
    postings.checked(propertyId, now);
  }

  public List<PropertyKey> dueForCheck() {
    return settings.enabled()
        ? postings.dueForCheck(clock.instant().minus(CHECK_INTERVAL), CHECK_LIMIT)
        : List.of();
  }

  private Long assignee(AdFacts current) {
    Long officeId = current.property().officeId();
    Long manager = current.property().managingMembershipId();
    return guard.canManage(officeId, manager) ? manager : guard.approvedOwner(officeId);
  }

  private void apply(PostingRow posting, AdFacts current, Long assignee, Instant now) {
    List<String> closed = AdContentBuilder.closedReasons(current, posting.dealType());
    if (posting.exportedContent() == null) {
      if (!closed.isEmpty()) {
        postings.cancelled(posting.id(), now);
        event(posting, AdEventAction.AUTO_CANCELLED, now);
      }
      return;
    }
    List<String> reasons = closed;
    AdAttention next = AdAttention.TAKE_DOWN;
    if (closed.isEmpty()) {
      AdContentView published =
          posting.liveContent() == null ? posting.exportedContent() : posting.liveContent();
      reasons =
          AdContent.changedKeys(
              published,
              AdContentBuilder.build(current, posting.dealType(), TimeRules.displayDate(now))
                  .content());
      next = reasons.isEmpty() ? AdAttention.NONE : AdAttention.FIX;
    }
    if (next != posting.attention() || !reasons.equals(posting.attentionReasons())) {
      postings.attention(posting.id(), next, reasons, now);
    }
    if (next != posting.attention()) {
      event(
          posting,
          switch (next) {
            case NONE -> AdEventAction.RESOLVED;
            case FIX -> AdEventAction.NEEDS_FIX;
            case TAKE_DOWN -> AdEventAction.NEEDS_TAKE_DOWN;
          },
          now);
    }
    if (next == AdAttention.NONE) {
      closeTask(posting);
    } else {
      boolean changed = next != posting.attention() || !reasons.equals(posting.attentionReasons());
      syncTask(posting, next, changed, current, assignee);
    }
  }

  private void syncTask(
      PostingRow posting, AdAttention next, boolean changed, AdFacts current, Long assignee) {
    String title =
        (next == AdAttention.TAKE_DOWN ? TAKE_DOWN_PREFIX : FIX_PREFIX) + current.property().name();
    if (posting.taskId() != null && tasks.retitle(posting.officeId(), posting.taskId(), title)) {
      if (assignee != null
          && !assignee.equals(posting.taskMembershipId())
          && tasks.reassign(
              posting.officeId(), posting.taskId(), posting.taskMembershipId(), assignee)) {
        postings.task(posting.id(), posting.taskId(), assignee);
      }
      return;
    }
    if (assignee != null && (changed || posting.taskMembershipId() == null)) {
      Long task = tasks.open(posting.officeId(), assignee, posting.propertyId(), title);
      postings.task(posting.id(), task, assignee);
    }
  }

  void closeTask(PostingRow posting) {
    if (posting.taskId() != null) {
      tasks.complete(posting.officeId(), posting.taskId());
    }
    if (posting.taskMembershipId() != null) {
      postings.task(posting.id(), null, null);
    }
  }

  private void event(PostingRow posting, AdEventAction action, Instant now) {
    postings.event(posting.officeId(), posting.id(), action, null, now);
  }
}
