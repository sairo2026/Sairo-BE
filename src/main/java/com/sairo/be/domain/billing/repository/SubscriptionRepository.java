package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface SubscriptionRepository extends JpaRepository<Subscription, Long> {

  Optional<Subscription> findByOfficeId(Long officeId);

  @Query("select s.id from Subscription s where s.officeId = :officeId")
  Optional<Long> findIdByOfficeId(Long officeId);

  @Modifying
  @Query(
      """
      update Subscription s set s.updatedAt = :now, s.version = s.version + 1
      where s.officeId = :officeId
      """)
  int touchByOfficeId(Long officeId, Instant now);

  List<Subscription> findByStatusAndFirstBillingScheduledAtLessThanEqual(
      SubscriptionStatus status, Instant at);

  List<Subscription> findByStatusAndCurrentPeriodEndLessThanEqual(
      SubscriptionStatus status, Instant at);

  List<Subscription> findByStatusIn(Collection<SubscriptionStatus> statuses);

  List<Subscription> findByStatusAndPrePaymentSinceLessThanEqual(
      SubscriptionStatus status, Instant at);

  List<Subscription> findByStatusAndCurrentPeriodEndGreaterThanAndCurrentPeriodEndLessThanEqual(
      SubscriptionStatus status, Instant after, Instant until);

  List<Subscription> findByStatusAndTrialEndsAtGreaterThanAndTrialEndsAtLessThanEqual(
      SubscriptionStatus status, Instant after, Instant until);
}
