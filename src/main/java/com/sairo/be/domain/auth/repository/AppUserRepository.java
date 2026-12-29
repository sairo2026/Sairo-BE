package com.sairo.be.domain.auth.repository;

import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.entity.AppUser;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AppUserRepository extends JpaRepository<AppUser, Long> {

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select u from AppUser u where u.id = :id")
  Optional<AppUser> findForUpdate(@Param("id") Long id);

  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query("select u from AppUser u where u.id = :id")
  Optional<AppUser> findForShare(@Param("id") Long id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select u from AppUser u where u.kakaoProviderKey = :key")
  Optional<AppUser> findByKakaoProviderKeyForUpdate(@Param("key") String key);

  Optional<AppUser> findByKakaoProviderKeyAndAccountStatus(
      String kakaoProviderKey, AccountStatus accountStatus);

  Optional<AppUser> findByKakaoProviderKey(String kakaoProviderKey);

  Optional<AppUser> findByEmail(String email);

  boolean existsByEmail(String email);

  boolean existsByEmailAndAccountStatus(String email, AccountStatus accountStatus);

  boolean existsByEmailAndEmailVerifiedAtIsNotNullAndAccountStatus(
      String email, AccountStatus accountStatus);

  @Query("select u.id from AppUser u where u.email = :email")
  Optional<Long> findIdByEmail(@Param("email") String email);

  @Query("select u.id from AppUser u where u.kakaoProviderKey = :key")
  Optional<Long> findIdByKakaoProviderKey(@Param("key") String key);

  boolean existsByIdAndEmailAndAccountStatusAndPasswordHashIsNotNull(
      Long id, String email, AccountStatus accountStatus);

  boolean existsByPhoneAndPhoneVerifiedAtIsNotNullAndAccountStatus(
      String phone, AccountStatus accountStatus);

  Optional<AppUser> findFirstByPhoneAndPhoneVerifiedAtIsNotNullAndAccountStatus(
      String phone, AccountStatus accountStatus);
}
