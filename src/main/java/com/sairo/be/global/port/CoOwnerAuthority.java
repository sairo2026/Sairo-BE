package com.sairo.be.global.port;

public interface CoOwnerAuthority {

  enum Permission {
    STAFF,
    CONSENT
  }

  boolean allows(Long officeId, Long membershipId, Permission permission);
}
