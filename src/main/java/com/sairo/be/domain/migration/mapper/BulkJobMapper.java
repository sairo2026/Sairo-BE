package com.sairo.be.domain.migration.mapper;

import com.sairo.be.domain.migration.dto.response.BulkJobItemsResponse;
import com.sairo.be.domain.migration.dto.response.BulkJobResponse;
import com.sairo.be.domain.migration.repository.BulkJobRepository.ItemView;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Job;
import com.sairo.be.global.support.TimeRules;

public final class BulkJobMapper {

  private BulkJobMapper() {}

  public static BulkJobResponse toResponse(Job job) {
    int unprocessed = job.total() - job.processed();
    return new BulkJobResponse(
        job.id(),
        job.kind().name(),
        job.status().name(),
        job.total(),
        job.processed(),
        job.succeeded(),
        job.unchanged(),
        job.failed(),
        unprocessed,
        job.failureReason(),
        job.status().active(),
        job.status().retryable() && job.hasRetryableItems(),
        job.managingMembershipId(),
        job.categoryId(),
        job.onlyUnassigned(),
        job.sourceBatchId(),
        job.createdByMembershipId(),
        TimeRules.toDisplayOffset(job.createdAt()),
        TimeRules.toDisplayOffset(job.startedAt()),
        TimeRules.toDisplayOffset(job.finishedAt()));
  }

  public static BulkJobItemsResponse.Item toItem(Job job, ItemView item) {
    return new BulkJobItemsResponse.Item(
        item.itemNo(),
        job.kind().targetType(),
        item.targetId(),
        item.name(),
        item.result(),
        item.reason(),
        item.version());
  }
}
