package com.sairo.be.global.support;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "총건수에 상한이 있는 목록 응답이다. 앞의 네 필드는 PageResponse와 같다.")
public record CappedPageResponse<T>(
    @Schema(description = "현재 페이지의 항목") List<T> items,
    @Schema(description = "0부터 시작하는 페이지 번호", example = "0") int page,
    @Schema(description = "페이지 크기", example = "25") int size,
    @Schema(
            description =
                "전체 항목 수. capped이면 정확한 값이 아니라 현재 쪽까지 확인된 하한이며 항상 offset+items.length 이상이다.",
            example = "0")
        long totalElements,
    @Schema(description = "일치 건수가 cappedAt을 넘어 totalElements가 하한값인지 여부") boolean capped,
    @Schema(
            description = "총건수를 센 상한이다. capped가 false이면 적용된 상한값일 뿐 건수가 이 값 이하임을 뜻한다",
            example = "10000")
        int cappedAt,
    @Schema(description = "다음 쪽이 있는지 여부") boolean hasNext) {

  public static <T> CappedPageResponse<T> of(
      List<T> items, int page, int size, PageTotals.Resolved totals) {
    return new CappedPageResponse<>(
        List.copyOf(items),
        page,
        size,
        totals.totalElements(),
        totals.capped(),
        PageTotals.CAP,
        totals.hasNext());
  }
}
