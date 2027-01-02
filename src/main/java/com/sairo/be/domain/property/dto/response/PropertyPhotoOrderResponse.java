package com.sairo.be.domain.property.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "매물 사진 순서. 맨 앞이 대표 사진이다.")
public record PropertyPhotoOrderResponse(Long propertyId, List<Item> photos, Long version) {

  @Schema(name = "PropertyPhotoOrderItem")
  public record Item(Long photoId, int sortOrder) {}
}
