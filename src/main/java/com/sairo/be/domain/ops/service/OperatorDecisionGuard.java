package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import jakarta.persistence.EntityManager;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Profile("!migrate")
@Component
public class OperatorDecisionGuard {

  private final OperatorAccountRepository accounts;
  private final OperatorStepUpState stepUp;
  private final EntityManager entityManager;

  public OperatorDecisionGuard(
      OperatorAccountRepository accounts, OperatorStepUpState stepUp, EntityManager entityManager) {
    this.accounts = accounts;
    this.stepUp = stepUp;
    this.entityManager = entityManager;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void begin(long operatorId, HttpSession session, OperatorRole... anyOf) {
    List<OperatorRole> roles = enter(operatorId, session, anyOf);
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void beforeCommit(boolean readOnly) {
            flushChanges();
            confirm(operatorId, session, roles);
          }
        });
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Runnable beginIrreversible(long operatorId, HttpSession session, OperatorRole... anyOf) {
    List<OperatorRole> roles = enter(operatorId, session, anyOf);
    return () -> confirm(operatorId, session, roles);
  }

  private List<OperatorRole> enter(long operatorId, HttpSession session, OperatorRole... anyOf) {
    List<OperatorRole> roles = List.of(anyOf);
    stepUp.require(session);
    accounts.lockAuthority(operatorId);
    confirm(operatorId, session, roles);
    return roles;
  }

  private void flushChanges() {
    try {
      entityManager.flush();
    } catch (RuntimeException e) {
      RuntimeException translated =
          EntityManagerFactoryUtils.convertJpaAccessExceptionIfPossible(e);
      throw translated == null ? e : translated;
    }
  }

  private void confirm(long operatorId, HttpSession session, List<OperatorRole> roles) {
    if (roles.stream().noneMatch(role -> accounts.isActiveWithRole(operatorId, role))) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    stepUp.require(session);
  }
}
