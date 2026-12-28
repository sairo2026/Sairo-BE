package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.office.service.InternalTestAccountLookup;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class InternalTestAccountLookupAdapter implements InternalTestAccountLookup {

  private final AppUserRepository users;

  public InternalTestAccountLookupAdapter(AppUserRepository users) {
    this.users = users;
  }

  @Override
  public boolean isActive(long userId) {
    return users
        .findById(userId)
        .filter(user -> user.getAccountStatus() == AccountStatus.ACTIVE)
        .isPresent();
  }
}
