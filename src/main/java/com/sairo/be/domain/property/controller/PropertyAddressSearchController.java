package com.sairo.be.domain.property.controller;

import com.sairo.be.domain.property.service.PropertyAddressCatalog;
import com.sairo.be.domain.property.service.PropertyAddressCatalog.Result;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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
@RequestMapping("/api/addresses")
public class PropertyAddressSearchController {

  @Schema(name = "PropertyAddressLookupRequest")
  public record SearchRequest(@NotBlank @Size(max = 100) String query) {}

  private final PropertyAddressCatalog catalog;

  public PropertyAddressSearchController(PropertyAddressCatalog catalog) {
    this.catalog = catalog;
  }

  @Operation(summary = "매물의 도로명·지번 기본 주소 조회", description = "상세주소 없이 검색어를 본문으로 전송한다.")
  @RequiresAccess(AccessPermission.STAFF)
  @PostMapping("/search")
  public ResponseEntity<Result> search(
      @Valid @RequestBody SearchRequest body, @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(catalog.search(principal.membershipId(), body.query()));
  }
}
