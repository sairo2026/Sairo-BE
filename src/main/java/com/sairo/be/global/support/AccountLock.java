package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.Collection;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class AccountLock {

  private final JdbcClient jdbcClient;

  public AccountLock(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void requireActive(long userId) {
    if (!lockActive(userId)) {
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean allActive(Collection<Long> userIds) {
    boolean active = true;
    for (Long userId : new TreeSet<>(userIds)) {
      active &= lockActive(userId);
    }
    return active;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean ownsVerifiedEmail(long userId, String email) {
    return jdbcClient
        .sql(
            "SELECT id FROM app_user WHERE id = :id AND account_status = 'ACTIVE' AND lower(email)"
                + " = lower(:email) AND email_verified_at IS NOT NULL FOR SHARE")
        .param("id", userId)
        .param("email", email)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  private boolean lockActive(long userId) {
    return jdbcClient
        .sql("SELECT id FROM app_user WHERE id = :id AND account_status = 'ACTIVE' FOR SHARE")
        .param("id", userId)
        .query(Long.class)
        .optional()
        .isPresent();
  }
}
