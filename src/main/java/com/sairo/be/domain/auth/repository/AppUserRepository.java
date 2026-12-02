package com.sairo.be.domain.auth.repository;

import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.entity.AppUser;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AppUserRepository extends JpaRepository<AppUser, Long> {

  Optional<AppUser> findByKakaoProviderKeyAndAccountStatus(
      String kakaoProviderKey, AccountStatus accountStatus);

  Optional<AppUser> findByKakaoProviderKey(String kakaoProviderKey);

  Optional<AppUser> findByEmail(String email);

  boolean existsByEmail(String email);

  boolean existsByIdAndEmail(Long id, String email);

  boolean existsByPhoneAndPhoneVerifiedAtIsNotNullAndAccountStatus(
      String phone, AccountStatus accountStatus);

  Optional<AppUser> findFirstByPhoneAndPhoneVerifiedAtIsNotNullAndAccountStatus(
      String phone, AccountStatus accountStatus);
}
