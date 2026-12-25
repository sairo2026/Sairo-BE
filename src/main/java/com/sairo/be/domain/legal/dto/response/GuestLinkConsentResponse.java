package com.sairo.be.domain.legal.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(
    description =
        "비회원 링크에서 입력하기 전에 받는 개인정보 수집·이용 필수 동의 문구. 제출 본문의 privacyConsent.copyVersion에 copyVersion을 그대로 보낸다.")
public record GuestLinkConsentResponse(
    @Schema(
            description = "동의 목적 코드. 경로가 정하므로 제출 본문에는 보내지 않는다",
            allowableValues = {"GUEST_LINK_CONSENT_CUSTOMER", "GUEST_LINK_CONSENT_APPROVER"})
        String purposeCode,
    @Schema(description = "동의 문구 버전") String copyVersion,
    @Schema(description = "동의 체크 문구") String checkText,
    @Schema(description = "체크 문구 아래에 보여 줄 항목. 서버가 값을 아는 변수는 채워져 있고 모르는 변수는 {이름} 자리가 남아 있다")
        List<Item> items,
    @Schema(description = "보관 일수. 항목 문구에 이미 채워져 있다") int retentionDays,
    @Schema(
            description =
                "FE가 채워야 하는 변수 이름. 이 이름의 {이름} 자리가 items 문구에 남아 있다. 사무소명과 사무소 업무 연락처가 사무소를 하나로 정할 수 없는 응답에서는 비어 있지 않을 수 있다")
        List<String> unresolvedVariables,
    @Schema(
            description =
                "변수를 채우기 전 원문. 체크 문구와 항목을 '라벨: 문구' 줄로 이어 붙인 LF 줄바꿈 문자열이며 contentHash가 이 문자열의 해시다")
        String sourceText,
    @Schema(description = "sourceText의 UTF-8 SHA-256 소문자 16진 64자") String contentHash) {

  @Schema(description = "동의 문구 항목")
  public record Item(String code, String label, String text) {}
}
