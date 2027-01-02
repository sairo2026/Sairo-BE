package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import java.time.Clock;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Slf4j
@Profile("!migrate")
@Service
public class RevokedApprovalSpreadService {

  static final int BATCH_SIZE = 200;
  private static final int MAX_ROUNDS = 10;

  private final ScheduleItemRepository itemRepository;
  private final RevokedApprovalSpreadProcessor processor;
  private final Clock clock;

  public RevokedApprovalSpreadService(
      ScheduleItemRepository itemRepository,
      RevokedApprovalSpreadProcessor processor,
      Clock clock) {
    this.itemRepository = itemRepository;
    this.processor = processor;
    this.clock = clock;
  }

  public int spread() {
    int raised = 0;
    long after = 0;
    for (int round = 0; round < MAX_ROUNDS; round++) {
      List<Long> ids =
          itemRepository.findConfirmedWithRevokedApproval(clock.instant(), after, BATCH_SIZE);
      for (Long id : ids) {
        after = id;
        try {
          if (processor.raise(id)) {
            raised++;
          }
        } catch (RuntimeException e) {
          log.warn("철회된 승인을 쓴 조율의 재조율 전환에 실패했습니다. coordinationId={}", id, e);
        }
      }
      if (ids.size() < BATCH_SIZE) {
        break;
      }
    }
    return raised;
  }
}
