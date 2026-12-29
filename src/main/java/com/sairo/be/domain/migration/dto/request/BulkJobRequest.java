package com.sairo.be.domain.migration.dto.request;

import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import java.util.List;

public record BulkJobRequest(
    String kind,
    Selection selection,
    Long managingMembershipId,
    Long categoryId,
    Boolean onlyUnassigned) {

  public record Selection(
      String type,
      Long batchId,
      PropertyListRequest property,
      CustomerFilter customer,
      List<Item> items) {}

  public record CustomerFilter(String keyword, String role, Boolean archived) {
    @Override
    public String toString() {
      return "CustomerFilter[redacted]";
    }
  }

  public record Item(Long id, Long version) {}
}
