package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface BillingCustomerRepository extends JpaRepository<BillingCustomer, Long> {

  Optional<BillingCustomer> findByOfficeId(Long officeId);

  @Query(
      "select c.cardLast4 from BillingCustomer c where c.officeId = :officeId"
          + " and c.billingKeyEncrypted is not null"
          + " and c.billingKeyRegisteredAt >= :trustedSince")
  Optional<String> findRegisteredCardLast4(Long officeId, Instant trustedSince);

  boolean existsByOfficeIdAndTossCustomerKeyAndCustomerKeyExpiresAtAfter(
      Long officeId, String customerKey, Instant now);
}
