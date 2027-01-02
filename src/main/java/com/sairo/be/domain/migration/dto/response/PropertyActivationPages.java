package com.sairo.be.domain.migration.dto.response;

import com.sairo.be.domain.migration.dto.response.PropertyActivationResponse.Reason;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public final class PropertyActivationPages {

  private PropertyActivationPages() {}

  @Schema(name = "PropertyActivationPreview")
  public record Preview(
      String scope,
      long files,
      long waitingFiles,
      long total,
      long ready,
      @Schema(description = "그냥 담당자가 비어 있는 초안 수") long unassigned,
      @Schema(description = "가져온 자료의 담당자를 찾지 못해 비어 있는 초안 수") long unresolvedManagers,
      List<Reason> managerIssues,
      List<Reason> reasons,
      @Schema(nullable = true) Manager suggestedManager,
      @Schema(nullable = true) Long activeActivationId) {}

  @Schema(name = "PropertyActivationManager")
  public record Manager(
      long membershipId,
      String name,
      @Schema(description = "IMPORTER 가져온 본인, REQUESTER 누른 본인, OWNER 대표") String basis) {
    @Override
    public String toString() {
      return "Manager[" + basis + "]";
    }
  }

  @Schema(name = "PropertyActivationList")
  public record Activations(
      List<PropertyActivationResponse> items, int page, int size, boolean hasNext) {}

  @Schema(name = "PropertyActivationFiles")
  public record Files(List<File> items, int page, int size, boolean hasNext) {}

  @Schema(name = "PropertyActivationFile")
  public record File(
      long batchId,
      String fileName,
      @Schema(description = "WAITING, PENDING, RUNNING, COMPLETED, SKIPPED") String status,
      long total,
      long processed,
      long succeeded,
      long unchanged,
      long failed,
      List<Reason> reasons) {}

  @Schema(name = "PropertyActivationItems")
  public record Items(List<ItemResult> items, @Schema(nullable = true) String nextCursor) {}

  @Schema(name = "PropertyActivationItemResult")
  public record ItemResult(
      long propertyId,
      @Schema(nullable = true) String name,
      @Schema(nullable = true) Long batchId,
      long version,
      @Schema(description = "PENDING, SUCCEEDED, UNCHANGED, FAILED") String result,
      @Schema(nullable = true) String reason) {
    @Override
    public String toString() {
      return "ItemResult[redacted]";
    }
  }
}
