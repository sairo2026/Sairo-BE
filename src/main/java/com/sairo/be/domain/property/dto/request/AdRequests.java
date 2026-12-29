package com.sairo.be.domain.property.dto.request;

import com.sairo.be.domain.property.entity.AdTypes.AdApprovalKind;
import com.sairo.be.domain.property.entity.AdTypes.AdDirection;
import com.sairo.be.domain.property.entity.AdTypes.AdDirectionBasis;
import com.sairo.be.domain.property.entity.AdTypes.AdFloorBand;
import com.sairo.be.domain.property.entity.AdTypes.AdFormat;
import com.sairo.be.domain.property.entity.AdTypes.AdKind;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceItem;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceType;
import com.sairo.be.domain.property.entity.AdTypes.AdRegistryNote;
import com.sairo.be.domain.property.entity.AdTypes.AdWithdrawReason;
import com.sairo.be.domain.property.entity.DealType;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public final class AdRequests {

  private AdRequests() {}

  public record AdContactUpdateRequest(@NotNull String registeredPhone) {}

  public record AdChannelCreateRequest(@NotNull String name, @NotNull AdFormat format) {}

  public record AdChannelUpdateRequest(String name, AdFormat format, Boolean active) {}

  public record AdMonthlyCountRequest(@NotNull @Min(0) @Max(1_000_000) Integer reportedCount) {}

  public record AdProfileRequest(
      @NotNull AdKind kind,
      @NotNull String headline,
      String body,
      @NotNull String location,
      Boolean lotHiddenByClient,
      String usage,
      AdRegistryNote registryNote,
      @Min(-20) @Max(200) Integer floor,
      AdFloorBand floorBand,
      @Min(1) @Max(200) Integer totalFloors,
      AdApprovalKind approvalKind,
      LocalDate approvalDate,
      AdDirection direction,
      AdDirectionBasis directionBasis,
      @Min(0) @Max(100) Integer rooms,
      @Min(0) @Max(100) Integer bathrooms,
      Boolean immediateMoveIn,
      @Min(0) @Max(100_000) Integer parkingTotal,
      @DecimalMin("0") @DecimalMax("100") @Digits(integer = 3, fraction = 2)
          BigDecimal parkingPerHousehold,
      AdMaintenanceType maintenanceType,
      Map<AdMaintenanceItem, Long> maintenanceItems,
      Boolean maintenanceUnverified) {}

  public record AdConfirmRequest(
      @NotNull Long propertyId,
      @NotNull Long channelId,
      @NotNull DealType dealType,
      @NotNull String previewToken,
      @Size(max = 10) List<String> acknowledged) {}

  public record AdReconfirmRequest(
      @NotNull String previewToken, @Size(max = 10) List<String> acknowledged) {}

  public record AdPostedRequest(OffsetDateTime postedAt, String externalUrl, String externalRef) {}

  public record AdWithdrawRequest(OffsetDateTime withdrawnAt, @NotNull AdWithdrawReason reason) {}

  public record AdInflowRequest(@NotNull LocalDate receivedOn, Long customerId) {}
}
