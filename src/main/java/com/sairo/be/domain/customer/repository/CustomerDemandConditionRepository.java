package com.sairo.be.domain.customer.repository;

import com.sairo.be.domain.customer.entity.CustomerDemandCondition;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface CustomerDemandConditionRepository
    extends JpaRepository<CustomerDemandCondition, Long> {

  @Query("SELECT d.customerId FROM CustomerDemandCondition d WHERE d.id = :conditionId")
  Optional<Long> findCustomerId(Long conditionId);
}
