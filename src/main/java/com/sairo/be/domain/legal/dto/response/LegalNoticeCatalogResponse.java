package com.sairo.be.domain.legal.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "경로별 현행 법적 고지 문구 목록")
public record LegalNoticeCatalogResponse(
    @Schema(description = "경로 순서대로 한 경로에 항목 하나") List<Item> items) {

  @Schema(description = "한 경로의 현행 고지 문구")
  public record Item(
      @Schema(description = "경로 코드") String routeCode,
      @Schema(description = "확인 항목 코드") String itemCode,
      @Schema(description = "문구 버전") String version,
      @Schema(description = "제목") String title,
      @Schema(description = "본문") String body,
      @Schema(description = "확인 항목 문구") String confirmText,
      @Schema(
              description = "확인 방식. CHECKBOX는 체크박스, BUTTON은 확인 버튼",
              allowableValues = {"CHECKBOX", "BUTTON"})
          String confirmationMethod,
      @Schema(description = "제목·본문·확인 항목 문구의 내용 해시(SHA-256 소문자 16진 64자)") String contentHash) {}
}
