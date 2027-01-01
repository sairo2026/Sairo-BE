package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.entity.SubscriptionCancellation;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SubscriptionCancellationRepository
    extends JpaRepository<SubscriptionCancellation, Long> {

  Optional<SubscriptionCancellation> findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(
      Long subscriptionId);

  @Query(
      value =
          "SELECT c.* FROM subscription_cancellation c WHERE c.subscription_id = :subscription AND "
              + StandingCancellations.STANDING
              + " ORDER BY c.id DESC LIMIT 1",
      nativeQuery = true)
  Optional<SubscriptionCancellation> findStanding(@Param("subscription") Long subscriptionId);

  @Query(
      value = "SELECT id FROM office_membership WHERE id = :id FOR KEY SHARE",
      nativeQuery = true)
  Optional<Long> lockRequester(@Param("id") Long membershipId);
}
