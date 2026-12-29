package com.sairo.be.domain.migration.dto.request;

public final class ImportSessionRequests {

  private ImportSessionRequests() {}

  public record Create(String name) {}

  public record Mapping(Long batchId) {}

  public record Execute(Long managingMembershipId) {}
}
