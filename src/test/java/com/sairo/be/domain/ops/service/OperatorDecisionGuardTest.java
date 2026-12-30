package com.sairo.be.domain.ops.service;

import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

class OperatorDecisionGuardTest {

  private final OperatorAccountRepository accounts = mock(OperatorAccountRepository.class);
  private final OperatorStepUpState stepUp = mock(OperatorStepUpState.class);
  private final EntityManager entityManager = mock(EntityManager.class);
  private final OperatorDecisionGuard guard =
      new OperatorDecisionGuard(accounts, stepUp, entityManager);

  @BeforeEach
  void setUp() {
    TransactionSynchronizationManager.initSynchronization();
  }

  @AfterEach
  void tearDown() {
    TransactionSynchronizationManager.clearSynchronization();
  }

  @Test
  void 커밋_직전에_미뤄_둔_쓰기를_먼저_보낸_뒤_권한과_재인증을_다시_본다() {
    var session = new MockHttpSession();
    when(accounts.isActiveWithRole(1L, OperatorRole.PRIVACY)).thenReturn(true);
    guard.begin(1L, session, OperatorRole.PRIVACY);
    verifyNoInteractions(entityManager);
    clearInvocations(accounts, stepUp);

    TransactionSynchronizationUtils.triggerBeforeCommit(false);

    var order = inOrder(entityManager, accounts, stepUp);
    order.verify(entityManager).flush();
    order.verify(accounts).isActiveWithRole(1L, OperatorRole.PRIVACY);
    order.verify(stepUp).require(session);
  }
}
