package com.sairo.be.domain.migration.service;

import java.time.LocalDate;

public record ContractImportLink(
    Long propertyId,
    Long sellerCustomerId,
    Long buyerCustomerId,
    LocalDate endedOn,
    Long existingContractId) {

  ContractImportLink withExisting(Long contractId) {
    return new ContractImportLink(
        propertyId, sellerCustomerId, buyerCustomerId, endedOn, contractId);
  }
}
