package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.entity.SubscriptionCancellation;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SubscriptionCancellationRepository
    extends JpaRepository<SubscriptionCancellation, Long> {

  @Query(
      nativeQuery = true,
      value =
          """
          SELECT * FROM subscription_cancellation
           WHERE subscription_id = :subscriptionId AND revoked_at IS NULL
             AND NOT billing_cancellation_superseded(subscription_id, requested_at)
           ORDER BY id DESC LIMIT 1
          """)
  Optional<SubscriptionCancellation> findFirstBySubscriptionIdAndRevokedAtIsNullOrderByIdDesc(
      @Param("subscriptionId") Long subscriptionId);
}
