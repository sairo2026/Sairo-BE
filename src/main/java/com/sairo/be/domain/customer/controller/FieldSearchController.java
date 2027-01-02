package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.FieldSearchResponse;
import com.sairo.be.domain.customer.service.FieldSearchService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api")
@Tag(name = "FIELD_SEARCH", description = "현장 빠른 검색")
public class FieldSearchController {

  public record FieldSearchRequest(@Schema(description = "공백을 뺀 두 글자 이상, 50자 이하") String query) {}

  private final FieldSearchService searchService;

  public FieldSearchController(FieldSearchService searchService) {
    this.searchService = searchService;
  }

  @Operation(
      summary = "현장 빠른 검색",
      description =
          "매물 이름, 주소, 동·호, 사람 이름, 전화번호 끝 네 자리로 매물과 고객, 계약을 각각 최대 10건 찾는다."
              + " 계약 당사자 이름은 내가 담당하는 계약에서만 준다.")
  @PostMapping("/field-search")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ResponseEntity<FieldSearchResponse> search(
      @RequestBody FieldSearchRequest request, @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(searchService.search(principal, request.query()));
  }
}
