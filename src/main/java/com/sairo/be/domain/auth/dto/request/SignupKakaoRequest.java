package com.sairo.be.domain.auth.dto.request;

import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmationInput;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

@Schema(description = "카카오 가입 추가정보 입력 요청")
public record SignupKakaoRequest(
    @Schema(description = "담당자 표시 이름 1~50자", example = "홍길동") @NotBlank @Size(max = 200) String displayName,
    @Schema(description = "휴대폰 본인확인 증명 티켓. 본인확인이 필수일 때만 필요하다") String verifiedPhoneTicket,
    @Schema(description = "휴대폰 번호. 본인확인이 필수가 아닐 때 필수이며 미인증으로 저장한다") @Size(max = 30) String phone,
    @Schema(description = "참고용 이메일. 인증하지 않고 로그인 이메일로 쓰지 않는다") @Email @Size(max = 254) String kakaoReferenceEmail,
    @Schema(description = "동의한 약관 항목") @NotNull @Valid List<AgreedTermRequest> agreedTerms,
    @Schema(
            description =
                "법적 고지 확인(경로 SIGNUP). 카탈로그의 값을 그대로 보낸다. 생략하면 강제 설정이 꺼진 동안에는 기존처럼 처리하고 켜진 뒤에는 거부한다",
            nullable = true)
        @Valid LegalNoticeConfirmationInput legalNoticeConfirmation) {}
