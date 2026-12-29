package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.entity.AttemptResult;
import com.sairo.be.domain.billing.entity.BillingChargeAttempt;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BillingChargeAttemptRepository extends JpaRepository<BillingChargeAttempt, Long> {

  List<BillingChargeAttempt> findByInvoiceIdOrderByAttemptNoAsc(Long invoiceId);

  @Query(
      """
      select a from BillingChargeAttempt a join BillingInvoice i on i.id = a.invoiceId
       where i.subscriptionId = :subscriptionId and i.invoiceKind = 'SUBSCRIPTION'
         and i.status in :invoiceStatuses
         and a.result = com.sairo.be.domain.billing.entity.AttemptResult.FAILED
         and a.resolvedAt <= :closedBy
       order by a.id
      """)
  List<BillingChargeAttempt> findClosedOnInvoices(
      @Param("subscriptionId") Long subscriptionId,
      @Param("invoiceStatuses") List<InvoiceStatus> invoiceStatuses,
      @Param("closedBy") Instant closedBy);

  Optional<BillingChargeAttempt> findFirstByInvoiceIdOrderByAttemptNoDesc(Long invoiceId);

  Optional<BillingChargeAttempt> findFirstByInvoiceIdAndResultOrderByAttemptNoDesc(
      Long invoiceId, AttemptResult result);
}
