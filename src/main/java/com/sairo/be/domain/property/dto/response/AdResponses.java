package com.sairo.be.domain.property.dto.response;

import com.sairo.be.domain.property.entity.AdTypes.AdApprovalKind;
import com.sairo.be.domain.property.entity.AdTypes.AdDirection;
import com.sairo.be.domain.property.entity.AdTypes.AdDirectionBasis;
import com.sairo.be.domain.property.entity.AdTypes.AdFloorBand;
import com.sairo.be.domain.property.entity.AdTypes.AdKind;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceItem;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceType;
import com.sairo.be.domain.property.entity.AdTypes.AdRegistryNote;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public final class AdResponses {

  private AdResponses() {}

  public record AdContactView(String registeredPhone, long version) {}

  public record AdChannelView(
      Long channelId, String name, String format, boolean active, long version) {}

  public record AdChannelListView(
      boolean enabled, AdContactView contact, List<AdChannelView> channels) {}

  public record AdProfileView(
      AdKind kind,
      String headline,
      String body,
      String location,
      boolean lotHiddenByClient,
      String usage,
      AdRegistryNote registryNote,
      Integer floor,
      AdFloorBand floorBand,
      Integer totalFloors,
      AdApprovalKind approvalKind,
      LocalDate approvalDate,
      AdDirection direction,
      AdDirectionBasis directionBasis,
      Integer rooms,
      Integer bathrooms,
      boolean immediateMoveIn,
      Integer parkingTotal,
      BigDecimal parkingPerHousehold,
      AdMaintenanceType maintenanceType,
      Map<AdMaintenanceItem, Long> maintenanceItems,
      boolean maintenanceUnverified) {}

  public record AdProfileEnvelope(Long propertyId, long version, AdProfileView profile) {}

  public record AdItemView(String key, String label, String value) {}

  public record AdContentView(String headline, String body, List<AdItemView> items) {}

  public record AdPreviewView(
      boolean exportable,
      List<String> blockers,
      List<String> notices,
      AdContentView content,
      String text,
      Long activePostingId,
      String previewToken) {}

  public record AdPostingView(
      Long postingId,
      Long propertyId,
      String propertyName,
      Long channelId,
      String channelName,
      String dealType,
      String state,
      String attention,
      List<String> attentionReasons,
      Long confirmedByMembershipId,
      OffsetDateTime confirmedAt,
      OffsetDateTime exportedAt,
      OffsetDateTime postedAt,
      String externalUrl,
      String externalRef,
      OffsetDateTime withdrawnAt,
      String withdrawReason,
      long version) {}

  public record AdPostingListView(List<AdPostingView> items, Long nextCursor) {}

  public record AdPostingEventView(String action, Long membershipId, OffsetDateTime at) {}

  public record AdPostingDetailView(
      AdPostingView posting,
      AdContentView content,
      boolean needsConfirmation,
      List<String> blockers,
      List<String> notices,
      String previewToken,
      List<AdPostingEventView> events) {}

  public record AdExportView(
      AdPostingView posting,
      String format,
      String text,
      String fileName,
      String mediaType,
      String fileContent) {}

  public record AdInflowView(
      Long inflowId, LocalDate receivedOn, Long customerId, Long recordedByMembershipId) {}

  public record AdInflowListView(List<AdInflowView> items, Long nextCursor) {}

  public record AdReconciliationItemView(
      Long channelId,
      String channelName,
      Integer reportedCount,
      long recordedCount,
      long linkedCustomerCount,
      Long difference,
      long version) {}

  public record AdReconciliationView(String month, List<AdReconciliationItemView> items) {}
}
