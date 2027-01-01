package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.entity.Customer;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.CustomerRepository;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class CustomerReferenceService {

  public record CustomerSummary(Long customerId, String name, boolean archived) {}

  private final CustomerGuard guard;
  private final CustomerReadRepository readRepository;
  private final CustomerRepository customerRepository;

  public CustomerReferenceService(
      CustomerGuard guard,
      CustomerReadRepository readRepository,
      CustomerRepository customerRepository) {
    this.guard = guard;
    this.readRepository = readRepository;
    this.customerRepository = customerRepository;
  }

  public CustomerSummary resolveFinal(Long officeId, Long customerId) {
    guard.find(officeId, customerId);
    Customer finalCustomer =
        guard.find(officeId, readRepository.finalCustomerId(officeId, customerId));
    return new CustomerSummary(
        finalCustomer.getId(), finalCustomer.getName(), finalCustomer.isArchived());
  }

  public Long finalId(Long officeId, Long customerId) {
    return readRepository.finalCustomerId(officeId, customerId);
  }

  public Set<Long> mergedIds(Long officeId, Long customerId) {
    return new LinkedHashSet<>(readRepository.mergedSet(officeId, finalId(officeId, customerId)));
  }

  /** 연결 작업이 끝날 때까지 최종 고객의 보관·삭제·병합과 직렬화한다. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Long lockActiveFinalId(Long officeId, Long customerId) {
    Customer customer = guard.lockFinal(officeId, customerId);
    guard.requireNotMerged(customer.getId());
    guard.requireNotArchived(customer);
    return customer.getId();
  }

  public Map<Long, String> names(Collection<Long> customerIds) {
    Map<Long, String> result = new LinkedHashMap<>();
    for (Customer customer : customerRepository.findAllById(customerIds)) {
      result.put(customer.getId(), customer.getName());
    }
    return result;
  }
}
