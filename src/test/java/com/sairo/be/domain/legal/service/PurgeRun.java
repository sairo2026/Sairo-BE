package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.service.DeletionTargetService.Outcome;
import com.sairo.be.domain.legal.service.DeletionTargetService.Plan;
import org.springframework.transaction.support.TransactionTemplate;

record PurgeRun(TransactionTemplate transaction, DeletionTargetService targets) {

  Outcome execute(String targetType, long targetId, Plan plan) {
    transaction.executeWithoutResult(status -> targets.purge(targetType, targetId, plan));
    return targets.deleteFiles(targetType, targetId);
  }
}
