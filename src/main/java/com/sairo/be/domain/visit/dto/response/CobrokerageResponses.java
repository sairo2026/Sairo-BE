package com.sairo.be.domain.visit.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;

public final class CobrokerageResponses {

  private CobrokerageResponses() {}

  public record CobrokerageOfferItem(
      Long offerId,
      String state,
      Long granteeOfficeId,
      String granteeOfficeName,
      String scope,
      List<String> shareItems,
      @Schema(nullable = true) String offeredByName,
      OffsetDateTime offeredAt,
      OffsetDateTime respondBy,
      @Schema(nullable = true) OffsetDateTime expiresAt,
      @Schema(nullable = true) OffsetDateTime respondedAt,
      @Schema(nullable = true, description = "수락한 뒤 만들어진 신청 허용이다. 회수는 신청 허용 회수를 쓴다.")
          Long grantId) {}

  public record CobrokerageOfferPage(
      @Schema(description = "false이면 새 제안을 만들 수 없고 신청 허용이 바로 생긴다.") boolean enabled,
      List<CobrokerageOfferItem> items,
      int page,
      int size,
      boolean hasNext) {}

  public record CobrokerageEventItem(
      String eventType,
      String side,
      @Schema(nullable = true, description = "상대 사무소 구성원의 이름은 주지 않는다.") String actorName,
      OffsetDateTime occurredAt) {}

  public record CobrokerageEventsResponse(List<CobrokerageEventItem> items) {}

  public record ReceivedCobrokerageOffer(
      Long offerId,
      String state,
      String ownerOfficeName,
      @Schema(description = "수락 전에도 보이는 시·도와 시·군·구다.") String region,
      String categoryName,
      List<String> dealTypes,
      String scope,
      List<String> shareItems,
      OffsetDateTime offeredAt,
      OffsetDateTime respondBy,
      @Schema(nullable = true) OffsetDateTime expiresAt,
      boolean canRespond,
      @Schema(nullable = true) Long grantId,
      @Schema(nullable = true) Long propertyId) {}

  public record ReceivedCobrokeragePage(
      boolean enabled, List<ReceivedCobrokerageOffer> items, int page, int size, boolean hasNext) {}

  public record SharedPropertyResponse(
      Long offerId,
      Long propertyId,
      String ownerOfficeName,
      String propertyName,
      String propertyAddress,
      String categoryName,
      List<String> shareItems,
      @Schema(nullable = true) String addressDetail,
      List<SharedPropertyDeal> deals) {}

  public record SharedPropertyDeal(
      String dealType,
      @Schema(nullable = true) Long salePrice,
      @Schema(nullable = true) Long depositAmount,
      @Schema(nullable = true) Long monthlyRentAmount) {}
}
