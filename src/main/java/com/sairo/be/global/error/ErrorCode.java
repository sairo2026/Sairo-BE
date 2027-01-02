package com.sairo.be.global.error;

import lombok.Getter;
import org.springframework.http.HttpStatus;

@Getter
public enum ErrorCode {
  INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다."),
  ENCRYPTED_FILE_REJECTED(HttpStatus.BAD_REQUEST, "암호화된 파일은 업로드할 수 없습니다."),
  UNSUPPORTED_FILE_TYPE(HttpStatus.BAD_REQUEST, "XLS·XLSX·CSV가 아닌 이전 파일"),
  IMPORT_LIMIT_EXCEEDED(HttpStatus.BAD_REQUEST, "이전 파일의 행·열·시트 수 또는 내용 크기 한도 초과"),
  FEE_AMOUNT_MISMATCH(HttpStatus.BAD_REQUEST, "공급가액+세액이 합계와 다릅니다."),
  INCOMPLETE_FOR_ACTIVATION(HttpStatus.BAD_REQUEST, "활성등록 전환에 필요한 주소 또는 담당자 누락"),
  INCOMPLETE_FOR_SIGNING(HttpStatus.BAD_REQUEST, "체결에 필요한 값이 빠졌습니다."),
  INVALID_CONTRACT_PARTY(HttpStatus.BAD_REQUEST, "유효하지 않은 당사자입니다."),
  INVALID_RANGE(HttpStatus.BAD_REQUEST, "하한이 상한보다 크거나 종료일이 시작일보다 앞선 범위 값"),
  SENSITIVE_DATA_DETECTED(HttpStatus.BAD_REQUEST, "주민등록번호·전체 금융계좌 패턴 감지"),
  UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),
  INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않습니다."),
  STEP_UP_REQUIRED(HttpStatus.UNAUTHORIZED, "재인증이 필요합니다."),
  MFA_CODE_INVALID(HttpStatus.UNAUTHORIZED, "2차 인증 코드 불일치·만료"),
  WEBHOOK_AUTH_FAILED(HttpStatus.UNAUTHORIZED, "외부 서비스 수신 엔드포인트의 인증값 불일치"),
  APP_LOGIN_CODE_INVALID(
      HttpStatus.UNAUTHORIZED, "앱 로그인 코드가 올바르지 않거나 만료됐습니다. 로그인을 처음부터 다시 시작해 주세요."),
  PAYMENT_METHOD_REQUIRED(HttpStatus.PAYMENT_REQUIRED, "유효한 구독 구매 동의 또는 등록된 결제수단이 없는 상태의 결제 요청"),
  PAYMENT_FAILED(HttpStatus.PAYMENT_REQUIRED, "대표가 직접 요청한 결제가 PG에서 확정 실패"),
  BILLING_KEY_ISSUE_FAILED(HttpStatus.PAYMENT_REQUIRED, "토스 빌링키 발급 요청이 확정 실패"),
  CARD_ISSUER_NOT_SUPPORTED(
      HttpStatus.UNPROCESSABLE_ENTITY, "이 카드사는 아직 사용할 수 없습니다. 다른 카드를 등록해 주세요."),
  FORBIDDEN(HttpStatus.FORBIDDEN, "접근 권한이 없습니다."),
  STEP_UP_ACCOUNT_MISMATCH(HttpStatus.FORBIDDEN, "재인증 시 다른 카카오 계정으로 콜백"),
  SYSTEM_CATEGORY_IMMUTABLE(HttpStatus.FORBIDDEN, "기본 카테고리 수정·비활성화 시도"),
  AUTO_TASK_IMMUTABLE(
      HttpStatus.FORBIDDEN, "자동 생성 업무 삭제 시도, 제목·담당자·예정일 등 수정 시도, 완료 처리와 완료 취소 외 상태 변경 시도"),
  RETURN_GRANT_INVALID(HttpStatus.FORBIDDEN, "반환권한 만료·회수됨"),
  ARCHIVE_GRANT_INVALID(HttpStatus.FORBIDDEN, "보관권한 만료·종료됨"),
  DEPUTY_VISIT_LOCKED(HttpStatus.FORBIDDEN, "5배 한도 초과 시정 전 중개보조원의 방문업무 생성·확정"),
  REVIEW_CHECKLIST_INCOMPLETE(HttpStatus.FORBIDDEN, "필수 확인 항목 미완료 상태의 승인 시도"),
  SELF_APPROVAL_FORBIDDEN(HttpStatus.FORBIDDEN, "운영 승인 요청자·수혜자의 자기 승인"),
  DOWNLOAD_NOT_APPROVED(HttpStatus.FORBIDDEN, "다운로드 승인이 없는 접근으로 파일 요청"),
  RECONSENT_REQUIRED(HttpStatus.FORBIDDEN, "재동의가 필요한 약관 개정이 있어 업무 요청이 제한됨"),
  OFFICE_WRITE_RESTRICTED(
      HttpStatus.FORBIDDEN, "인증 회수·결제 전·미납 제한·구독 종료로 읽기만 가능한 사무소에서 업무 데이터 쓰기를 시도함"),
  APPLY_GRANT_INACTIVE(HttpStatus.FORBIDDEN, "신청 허용이 회수·만료됐거나 출입승인이 끝나 신청 권한이 없음"),
  APPROVER_READ_ONLY(HttpStatus.FORBIDDEN, "공동 승인자 출입승인으로 조건 입력·신청 비교·선택·평가·선호 지정을 시도함"),
  RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 리소스를 찾을 수 없습니다."),
  PUBLIC_LINK_NOT_FOUND(HttpStatus.NOT_FOUND, "유효하지 않거나 만료된 링크입니다."),
  PUBLIC_LINK_EXPIRED(HttpStatus.NOT_FOUND, "유효하지 않거나 만료된 링크입니다."),
  EVIDENCE_NOT_FOUND(HttpStatus.NOT_FOUND, "증빙서류 없이 다운로드 URL 요청"),
  PRICE_SCHEDULE_NOT_PUBLISHED(
      HttpStatus.NOT_FOUND, "시행 중인 표준 요금표 버전이 없음. 공개 요금 조회 GET /api/public/pricing이 쓴다"),
  COMPANY_INFO_NOT_PUBLISHED(HttpStatus.NOT_FOUND, "공개 사업자 정보 조회에 쓸 게시된 회사 제공 정보가 없음"),
  EXPORT_EXPIRED(HttpStatus.GONE, "생성 후 24시간이 지나 삭제된 내보내기 파일의 조회"),
  INVALID_TRANSITION(HttpStatus.CONFLICT, "현재 상태에서는 처리할 수 없습니다."),
  PENDING_REGISTRATION_EXISTS(HttpStatus.CONFLICT, "진행 중 신청·요청 중복"),
  PENDING_MEMBERSHIP_EXISTS(HttpStatus.CONFLICT, "진행 중 신청·요청 중복"),
  OFFICE_ALREADY_EXISTS(HttpStatus.CONFLICT, "같은 등록관청·개설등록번호의 사무소가 이미 있음"),
  LAST_OWNER(HttpStatus.CONFLICT, "사무소의 유일한 대표 대상 처리"),
  LAST_LOGIN_METHOD(HttpStatus.CONFLICT, "마지막 로그인수단 해제 시도"),
  DEPUTY_QUOTA_EXCEEDED(HttpStatus.CONFLICT, "중개보조원 5배 한도 초과 승인"),
  OFFICE_SEAT_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "사무소에 추가로 이용할 수 있는 사용자 정원이 없습니다."),
  TRANSFER_IN_PROGRESS(HttpStatus.CONFLICT, "대표 이전 중복·전제조건 실패"),
  TRANSFER_PRECONDITION_FAILED(HttpStatus.CONFLICT, "대표 이전 중복·전제조건 실패"),
  PROPERTY_ARCHIVED(HttpStatus.CONFLICT, "보관 매물 수정·거래제안 등록·수정·조율·계약 대상 시도"),
  PROPERTY_HAS_ACTIVE_COORDINATION(HttpStatus.CONFLICT, "진행 중 조율·계약 있는 매물 삭제·재등록 시도"),
  PROPERTY_HAS_ACTIVE_CONTRACT(HttpStatus.CONFLICT, "진행 중 조율·계약 있는 매물 삭제·재등록 시도"),
  OFFER_ALREADY_ACTIVE(HttpStatus.CONFLICT, "같은 유형의 활성 거래제안 중복"),
  CATEGORY_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "카테고리·필드 개수 상한 초과"),
  FIELD_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "카테고리·필드 개수 상한 초과"),
  CATEGORY_NAME_DUPLICATED(HttpStatus.CONFLICT, "같은 사무소 안의 카테고리명, 같은 카테고리 안의 필드명 중복"),
  FIELD_NAME_DUPLICATED(HttpStatus.CONFLICT, "같은 사무소 안의 카테고리명, 같은 카테고리 안의 필드명 중복"),
  FIRST_INQUIRY_ALREADY_EXISTS(HttpStatus.CONFLICT, "고객당 최초문의 중복"),
  SCHEDULE_CONFLICT(HttpStatus.CONFLICT, "담당자·고객·매물 방문시간 겹침"),
  SALE_CANNOT_TERMINATE(HttpStatus.CONFLICT, "매매 계약에 허용되지 않는 전이·명령"),
  CONTRACT_ACTION_NOT_ALLOWED(HttpStatus.CONFLICT, "매매 계약에 허용되지 않는 전이·명령"),
  VERSION_CONFLICT(HttpStatus.CONFLICT, "다른 곳에서 먼저 수정되었습니다. 새로 고친 뒤 다시 시도해 주세요."),
  PAYMENT_VERIFYING(HttpStatus.CONFLICT, "직전 결제 결과가 확인 중이라 새 결제를 요청할 수 없음"),
  LIVE_BILLING_CLOSE_CONFIRMATION_REQUIRED(
      HttpStatus.CONFLICT,
      "첫 결제를 마친 사무소를 닫으면 연체 시 수동 재시도 결제와 카드 재등록이 막힐 수 있습니다. 확인 후 confirmOpenPaidSubscription을 true로"
          + " 보내 주세요."),
  BILLING_AMOUNT_UNSUPPORTED(HttpStatus.CONFLICT, "PG 자동결제 최소 금액 미만은 승인 요청할 수 없음"),
  REFUND_VERIFICATION_PENDING(
      HttpStatus.CONFLICT, "같은 청구서에 PG 취소 결과를 확인하지 못한 환불이 있어 새 PG 취소를 실행할 수 없음"),
  CANCELLATION_ALREADY_EFFECTIVE(HttpStatus.CONFLICT, "이미 발효된 해지 예약의 철회 시도"),
  IMPORT_NOT_CANCELLABLE(HttpStatus.CONFLICT, "취소 기한 경과 또는 취소할 수 있는 신규 데이터 없음"),
  IMPORT_FILE_DELETED(HttpStatus.CONFLICT, "보관 기간이 지나 이전 원본 파일이 삭제되어 원본이 필요한 처리를 할 수 없음"),
  APPROVAL_INVALIDATED(HttpStatus.CONFLICT, "운영 승인 실행 직전 무효화 확인"),
  CONTRACT_REVISION_CONFLICT(HttpStatus.CONFLICT, "계약 핵심정보 버전 불일치 또는 체결 전 서류 첨부 시도"),
  CUSTOMER_ARCHIVED(HttpStatus.CONFLICT, "보관된 고객의 일반 수정"),
  CUSTOMER_NOT_ARCHIVED(HttpStatus.CONFLICT, "보관 상태가 아닌 고객의 복원 시도"),
  DOCUMENT_VERSION_CONFLICT(HttpStatus.CONFLICT, "이미 등록된 버전입니다."),
  TASK_ALREADY_CLAIMED(HttpStatus.CONFLICT, "다른 구성원이 먼저 맡은 업무입니다."),
  LEGAL_NOTICE_STALE(
      HttpStatus.CONFLICT, "법적 고지 문구가 바뀌었거나 확인한 내용이 현행 문구와 다릅니다. 최신 안내를 다시 확인해 주세요."),
  LEGAL_IDENTITY_ROLE_MISMATCH(
      HttpStatus.CONFLICT, "법적 신분과 계정 역할이 맞지 않습니다. 중개보조원 여부에 맞게 먼저 역할을 바꾼 뒤 다시 시도해 주세요."),
  EMAIL_ALREADY_REGISTERED(HttpStatus.CONFLICT, "이미 가입된 이메일"),
  PHONE_ALREADY_REGISTERED(HttpStatus.CONFLICT, "이미 다른 계정에 본인확인된 휴대폰 번호로 가입 시도"),
  FIELD_INACTIVE(HttpStatus.CONFLICT, "비활성 상태의 커스텀 필드에 값 입력"),
  KAKAO_ALREADY_LINKED(HttpStatus.CONFLICT, "이미 다른 계정에 연결된 카카오 식별값"),
  LIFECYCLE_ALREADY_SUPERSEDED(HttpStatus.CONFLICT, "이미 정정된 사건입니다."),
  LIFECYCLE_ORDER_CONFLICT(HttpStatus.CONFLICT, "생성 전에 보관·복원이 생길 수 없습니다."),
  PROPERTY_NOT_ARCHIVED(HttpStatus.CONFLICT, "보관 상태가 아닌 매물의 복원 시도"),
  TERMS_VERSION_CHANGED(
      HttpStatus.CONFLICT, "현재 시행 중인 약관·구독 구매·정기결제·카드 등록 안내 동의 버전과 일치하지 않음(가입 요청의 표시 버전 포함)"),
  TERMS_WITHDRAWAL_NOT_ALLOWED(HttpStatus.CONFLICT, "필수 약관·법정 고지성 항목 철회 시도"),
  ATTACHMENT_NOT_READY(HttpStatus.CONFLICT, "검사 중(PENDING)인 티켓 첨부 다운로드 시도"),
  ATTACHMENT_REJECTED(HttpStatus.CONFLICT, "보안 검사에서 차단된(REJECTED) 티켓 첨부 다운로드 시도"),
  CONSENT_TERMS_MISMATCH(HttpStatus.CONFLICT, "구독 구매 동의 요청의 인원·금액·기간이 서버 재계산값과 다름"),
  VERIFICATION_INCOMPLETE(HttpStatus.CONFLICT, "네 저장소 중 결과가 누락된 파기 검증"),
  INTEGRATION_PREREQUISITE_INCOMPLETE(
      HttpStatus.CONFLICT, "연동 운영 활성화·공급자·처리지역 변경의 계약·동의·고지 점검·승인 또는 회사 정보 게시·수신 시험 미완료"),
  INVITATION_ALREADY_PENDING(HttpStatus.CONFLICT, "같은 이메일로 대기 중인 운영자 초대가 이미 있음"),
  INVITATION_NOT_USABLE(
      HttpStatus.CONFLICT,
      "만료·취소·수락 완료된 운영자 초대. 오류 본문에 invitationState(EXPIRED,CANCELLED,ACCEPTED)를 포함한다"),
  OPERATOR_ALREADY_EXISTS(HttpStatus.CONFLICT, "이미 운영자 계정이 있는 카카오 식별값"),
  ASSIGNEE_NOT_ELIGIBLE(
      HttpStatus.CONFLICT, "해당 업무 역할(SUPPORT, 대사 담당은 BILLING)이 활성이 아닌 운영자를 담당자로 지정"),
  ASSIGNEE_REQUIRED(HttpStatus.CONFLICT, "재개에 필요한 활성 담당 운영자 없음"),
  QUOTE_EXPIRED(HttpStatus.CONFLICT, "유효기한이 지난 기업 견적의 수락·거절"),
  QUOTE_SUPERSEDED(HttpStatus.CONFLICT, "새 버전으로 대체된 기업 견적의 수락·거절"),
  IMPORT_BATCH_ALREADY_LINKED(HttpStatus.CONFLICT, "이미 다른 유료 이전 지원에 연결된 이전 실행 단위"),
  IMPORT_MANAGED_BY_SUPPORT(HttpStatus.CONFLICT, "취소·거절되지 않은 유료 이전 지원에 연결된 실행 단위의 직접 매핑·실행"),
  IMPORT_UPLOAD_ALREADY_EXISTS(HttpStatus.CONFLICT, "이미 올린 파일입니다. 다시 올리면 자료가 두 벌이 될 수 있습니다."),
  CHANGE_REQUEST_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "표준 범위에 포함된 수정 요청 1회 초과"),
  MAPPING_REQUIRED(HttpStatus.CONFLICT, "확정된 매핑 없이 대표 검수 제출"),
  APPROVED_MAPPING_MISMATCH(HttpStatus.CONFLICT, "대표가 승인한 매핑 버전과 실행 매핑 불일치"),
  RAW_ACCESS_EXPIRED(HttpStatus.CONFLICT, "원문 접근 60분 창 만료"),
  RAW_ACCESS_REVOKED(HttpStatus.CONFLICT, "회수된 원문 접근"),
  RAW_DOWNLOAD_ALREADY_USED(HttpStatus.CONFLICT, "이미 전달된 원문 다운로드 파일의 재요청"),
  IDENTITY_NOT_VERIFIED(HttpStatus.CONFLICT, "본인확인이 완료되지 않은 개인정보 요청의 승인·제한"),
  LAST_SECURITY_ADMIN(HttpStatus.CONFLICT, "마지막 활성 보안관리자의 비활성화·역할 회수"),
  LAST_REPRESENTATIVE(HttpStatus.CONFLICT, "마지막 활성 대표의 비활성화·대표 권한 회수"),
  REPRESENTATIVE_ROLE_NOT_ASSIGNABLE(HttpStatus.CONFLICT, "역할 변경으로는 대표 권한을 줄 수 없음(대표 지정 절차로만 지정)"),
  VISIT_REQUEST_DUPLICATE_ACTIVE(HttpStatus.CONFLICT, "같은 후보 매물에 신청 대기 또는 선택됨 신청이 이미 있음"),
  VISIT_REQUEST_INVALID_STATE(HttpStatus.CONFLICT, "현재 신청 상태에서 허용되지 않는 작업"),
  APPROVER_CONDITION_EXPIRED(HttpStatus.CONFLICT, "승인자 조건의 적용 기간이 만료됨"),
  IMPACT_NOT_ACKNOWLEDGED(HttpStatus.CONFLICT, "조건 변경이 기존 확정 방문에 영향을 주는데 확인하지 않음"),
  VISIT_REVIEW_WINDOW_CLOSED(HttpStatus.CONFLICT, "평가 대상 방문의 결과가 완료가 아니거나 평가 입력 기한이 지남"),
  VISIT_REVIEW_LOCKED(HttpStatus.CONFLICT, "이의 제기 접수·운영자 삭제·수정 횟수 초과로 평가를 수정·철회·이의 제기할 수 없음"),
  VISIT_REVIEW_DISPUTE_EXISTS(HttpStatus.CONFLICT, "이 평가에 이미 이의가 접수됨"),
  VISIT_REVIEW_DISPUTE_WINDOW_CLOSED(HttpStatus.CONFLICT, "평가 마지막 입력 시각부터 30일이 지나 이의를 낼 수 없음"),
  PREFERRED_BROKER_DUPLICATE(HttpStatus.CONFLICT, "이미 활성 선호 중개사로 지정된 중개사"),
  START_CUSTOMER_AGREEMENT_EXISTS(HttpStatus.CONFLICT, "사무소에 등록됨 또는 승인됨 시작 고객 합의가 이미 있음"),
  START_CUSTOMER_WINDOW_CLOSED(HttpStatus.CONFLICT, "승인 시각 또는 체결일이 시작 고객 이벤트 가입 창 밖"),
  START_CUSTOMER_QUOTA_EXCEEDED(HttpStatus.CONFLICT, "시작 고객 이벤트의 승인 합의 수가 상한에 도달"),
  PRICE_CHANGE_NOTICE_CLOSED(HttpStatus.CONFLICT, "응답 기한이 지났거나 이미 결정된 가격 변경 안내"),
  TRIAL_EVENT_WINDOW_OVERLAP(HttpStatus.CONFLICT, "활성 또는 예약 상태 일반 체험 이벤트의 가입 창이 겹침"),
  NOTICE_VERSION_CHANGED(HttpStatus.CONFLICT, "비회원 링크 또는 승인자 계정 제출이 보여 준 개인정보 안내 버전이 시행 버전과 다름"),
  CONSENT_VERSION_CHANGED(HttpStatus.CONFLICT, "비회원 링크 제출이 동의한 개인정보 수집·이용 문구 버전이 시행 버전과 다름"),
  GUEST_INTAKE_ALREADY_CONVERTED(HttpStatus.CONFLICT, "이미 권리 요청으로 전환된 비회원 접수"),
  TAX_DOCUMENT_ALREADY_ISSUED(HttpStatus.CONFLICT, "같은 청구서와 종류에 발급됨 기록이 이미 있음"),
  TAX_INVOICE_NOT_ELIGIBLE(HttpStatus.CONFLICT, "증빙을 기록하거나 수정 발급할 수 없는 청구서·기록 상태"),
  APPLY_GRANT_DUPLICATE_ACTIVE(HttpStatus.CONFLICT, "같은 출입승인·같은 허용 대상의 활성 허용이 이미 있음"),
  PRIMARY_APPROVER_EXISTS(HttpStatus.CONFLICT, "같은 기간 유효한 대표 승인자 출입승인이 이미 있음"),
  APPROVER_APPROVAL_ALREADY_LINKED(HttpStatus.CONFLICT, "출입승인이 이미 다른 승인자 프로필에 연결됨"),
  FILE_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "이전 파일이 올릴 수 있는 크기를 넘음"),
  GOOGLE_SHEET_TOO_LARGE(
      HttpStatus.CONTENT_TOO_LARGE, "구글 시트가 커서 바로 가져올 수 없습니다. XLSX로 내려받아 파일로 올려 주세요."),
  GOOGLE_SHEET_AUTH_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "구글 연결이 끝났습니다. 다시 연결하거나 파일로 올려 주세요."),
  GOOGLE_SHEET_ACCESS_DENIED(
      HttpStatus.UNPROCESSABLE_CONTENT, "구글 시트를 열 수 없습니다. 시트와 권한을 확인하거나 파일로 올려 주세요."),
  GOOGLE_SHEET_NOT_SUPPORTED(HttpStatus.UNPROCESSABLE_CONTENT, "구글 시트로 읽을 수 없는 파일입니다. 파일로 올려 주세요."),
  GOOGLE_SHEET_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "지금은 구글 시트를 바로 가져올 수 없습니다. 파일로 올려 주세요."),
  CANDIDATE_NOT_ALLOWED(
      HttpStatus.UNPROCESSABLE_CONTENT, "조율 후보·기간 제약 위반(허용이 없거나 회수된 다른 사무소 매물 포함)"),
  CANDIDATE_LIMIT_EXCEEDED(
      HttpStatus.UNPROCESSABLE_CONTENT, "조율 후보·기간 제약 위반(허용이 없거나 회수된 다른 사무소 매물 포함)"),
  PERIOD_TOO_LONG(HttpStatus.UNPROCESSABLE_CONTENT, "조율 후보·기간 제약 위반(허용이 없거나 회수된 다른 사무소 매물 포함)"),
  ACCESS_APPROVAL_MISSING(HttpStatus.UNPROCESSABLE_CONTENT, "출입승인 없음·범위 밖 시간 제출"),
  TIME_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_CONTENT, "출입승인 없음·범위 밖 시간 제출"),
  TOKEN_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "이메일·휴대폰 인증 티켓 또는 재설정 토큰 무효·만료"),
  TOKEN_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "이메일·휴대폰 인증 티켓 또는 재설정 토큰 무효·만료"),
  VERIFICATION_CODE_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "휴대폰 인증번호 불일치"),
  APPROVER_CONDITION_MISSING(HttpStatus.UNPROCESSABLE_CONTENT, "승인자 조건이 아직 등록되지 않음"),
  APPROVER_CONDITION_VIOLATED(HttpStatus.UNPROCESSABLE_CONTENT, "신청 구간이 승인자 조건 또는 고객 가능 시간에 맞지 않음"),
  ATTACHMENT_TYPE_NOT_ALLOWED(
      HttpStatus.UNPROCESSABLE_CONTENT, "티켓 첨부의 형식 비허용(PDF·JPG·PNG 외)·파일당 20MB 초과·티켓당 10개 초과"),
  ATTACHMENT_TOO_LARGE(
      HttpStatus.UNPROCESSABLE_CONTENT, "티켓 첨부의 형식 비허용(PDF·JPG·PNG 외)·파일당 20MB 초과·티켓당 10개 초과"),
  ATTACHMENT_LIMIT_EXCEEDED(
      HttpStatus.UNPROCESSABLE_CONTENT, "티켓 첨부의 형식 비허용(PDF·JPG·PNG 외)·파일당 20MB 초과·티켓당 10개 초과"),
  PREFERRED_BROKER_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "출입승인당 활성 선호 중개사 상한 5명 초과"),
  PRICE_NOTICE_PERIOD_TOO_SHORT(
      HttpStatus.UNPROCESSABLE_CONTENT, "새 요금표 효력 시각이 안내 시각 30일 뒤 이전(30일 뒤 정각은 허용)"),
  MARKETING_EMAIL_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "인증된 로그인 이메일이 없는 계정의 이메일 광고 수신 동의"),
  VERIFIED_EMAIL_REQUIRED(
      HttpStatus.UNPROCESSABLE_CONTENT,
      "필수 안내를 받을 인증된 로그인 이메일이 없어 진행할 수 없습니다. 이메일 인증을 먼저 완료해 주세요."),
  GUEST_CONTACT_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "비회원 권리 요청의 연락처 형식 오류"),
  TAX_RECIPIENT_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "세금계산서 수신 정보의 사업자등록번호·이메일 형식 오류"),
  APPLY_GRANT_TARGET_INVALID(
      HttpStatus.UNPROCESSABLE_CONTENT, "허용 대상이 자기 사무소이거나 없거나 인증 미완료이거나 대상 담당자가 승인된 대표·직원이 아님"),
  APPROVER_CLAIM_NOT_ALLOWED(
      HttpStatus.UNPROCESSABLE_CONTENT, "입력한 번호가 출입승인의 승인자 연락처와 맞지 않거나 연락처가 없는 출입승인"),
  BULK_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "일괄 적용 출입승인이 20개를 넘음"),
  DEVICE_LIMIT_EXCEEDED(
      HttpStatus.UNPROCESSABLE_CONTENT, "등록할 수 있는 기기 수를 넘었습니다. 사용하지 않는 기기를 해제한 뒤 다시 시도해 주세요."),
  UNSUPPORTED_PROMOTION_FREE_MONTHS(
      HttpStatus.BAD_REQUEST, "현재 첫 결제 동의 문구는 무료 기간 1개월 또는 3개월만 지원합니다."),
  FEATURE_NOT_OPEN(HttpStatus.FORBIDDEN, "현재 이용할 수 없는 기능입니다."),
  GUEST_CONSENT_REQUIRED(HttpStatus.FORBIDDEN, "이메일 인증을 사용하려면 먼저 선택 동의가 필요합니다."),
  SUBPROCESSING_STATUS_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "적용 중인 재위탁 고지를 확인할 수 없습니다."),
  SUBPROCESSING_CONSENT_REQUIRED(HttpStatus.FORBIDDEN, "재위탁 필수 동의가 없어 고객 개인정보 신규 저장·수정이 제한됨"),
  RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요."),
  LOGIN_LOCKED(HttpStatus.TOO_MANY_REQUESTS, "로그인이 일시적으로 제한되었습니다. 잠시 후 다시 시도해 주세요."),
  IMPORT_QUOTA_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "데이터 이전 월 한도 초과"),
  MFA_LOCKED(HttpStatus.TOO_MANY_REQUESTS, "2차 인증 5회 연속 실패로 15분 잠금"),
  VISIT_REQUEST_QUOTA_EXCEEDED(
      HttpStatus.TOO_MANY_REQUESTS, "구성원 또는 출입승인의 동시 신청(신청 대기와 선택됨) 한도 초과"),
  INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다."),
  SMS_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "문자 발송 수단이 구성되지 않아 휴대폰 인증번호를 보낼 수 없음"),
  EMAIL_DELIVERY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "이메일을 보내지 못했습니다. 잠시 후 다시 시도해 주세요."),
  PAYMENT_SYSTEM_UNAVAILABLE(
      HttpStatus.SERVICE_UNAVAILABLE, "결제 시스템 점검 중이라 카드 등록을 처리할 수 없음. 잠시 뒤 다시 시도"),
  SESSION_STORE_UNAVAILABLE(
      HttpStatus.SERVICE_UNAVAILABLE, "로그인 상태를 잠시 확인할 수 없습니다. 잠시 후 다시 시도해 주세요."),
  GOOGLE_SHEET_UNAVAILABLE(
      HttpStatus.SERVICE_UNAVAILABLE, "구글에서 시트를 읽지 못했습니다. 잠시 후 다시 시도하거나 파일로 올려 주세요."),
  SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "서비스 연결이 일시적으로 불안정합니다. 잠시 후 다시 시도해 주세요.");

  private final HttpStatus status;
  private final String message;

  ErrorCode(HttpStatus status, String message) {
    this.status = status;
    this.message = message;
  }

  public Boolean retryable() {
    if (this == SMS_UNAVAILABLE) {
      return Boolean.FALSE;
    }
    if (this == SERVICE_UNAVAILABLE || this == GOOGLE_SHEET_UNAVAILABLE) {
      return Boolean.TRUE;
    }
    if (this == IMPORT_QUOTA_EXCEEDED
        || this == VISIT_REQUEST_QUOTA_EXCEEDED
        || this == MFA_LOCKED) {
      return Boolean.FALSE;
    }
    int value = status.value();
    if (value == 429 || value == 408) {
      return Boolean.TRUE;
    }
    if (value >= 500) {
      return null;
    }
    return Boolean.FALSE;
  }
}
