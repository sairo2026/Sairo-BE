# BE 최종 종결 인계 (2026-12-01)

## 1. 최종 후보와 증거

| 항목 | 값 |
|---|---|
| BE PR | #539 (draft, dev 대상) |
| BE 최종 후보 해시 | `65450e8b20efb82e78a4b1832512893a55e73b09` |
| GitHub CI `test` | 이 해시에서 SUCCESS (2026-12-01 07:56Z) |
| Claude FINAL | Opus, 위 해시, **FINAL 판정: PASS** (이전 4회 델타 검토의 중요 결함은 모두 수정·시험 추가) |
| Codex FINAL | **미실행** (사용량 문제). 이것만 남음. 양쪽 FINAL 전에는 병합·배포하지 않는다 |
| FE | #611, 7c850fa (사용자 확인: CI 전체 PASS). Codex 대기 |
| 전체 Gradle 회귀 | 2,612건 통과, 실패 0, 건너뜀 1 (`b1f36ea` 기준). 건너뜀 1건은 `BootstrapOperatorIntegrationTest`(POSIX 권한 필요, Linux CI에서 실행) |
| 배포 스크립트 시험 | Linux(jq)에서 86건 중 84건 통과, 2건 건너뜀(compose 필요) |

## 2. Codex가 확인할 실제 시험 증거 (병합 대상 아님)

브랜치 `KimTaeHwan21/toss-live-probes-not-for-merge`(커밋 7ecfe2c 이후 추가분은 이 폴더 참고). 키는 포함하지 않으며 환경변수로 키 파일 경로를 받아야 실행된다.

| 시험 | 결과 파일 | 내용 |
|---|---|---|
| 실제 Toss 테스트 API 계약 22단계 | `toss-live-probe-result.txt` | 카드 직접 입력 빌링키, 결제, 부분·전액 환불, 같은 멱등키 재요청, 잔액 초과, 조회, 거래 목록 |
| 앱 전체(DB) 환불·대사 | `toss-real-flow-result.txt` | 이전 취소가 PG에 있는 환불은 새 취소 없이 완료, 미취소는 1건만 취소, 중복 실행 거절, PG 밖 직접 취소는 `UNATTRIBUTED`로 차단, 대사 구분 |
| 정기결제 스케줄러·실패·재시도 | `toss-real-scheduler-result.txt` | 갱신 스케줄러 실제 청구(승인 39,900원 확인), 중복 실행 시 청구 1건, 삭제된 빌링키 실패(`ALREADY_REMOVED_BILLING_KEY`)→`PAST_DUE_GRACE`, 카드 교체 후 재시도→`ACTIVE`, 대사 일치 |
| Resend 경보 흐름(시험용 송신기) | `resend-alert-probe-result.txt` | 최초·중복 0건·재발송·복구 메일, 장애 목록 일치 |
| 제품 `ResendMailSender`+HTML 렌더링 | `resend-product-probe-result.txt` | 경보·복구 2통 발송 수락 |

수신 확인(운영 메일함, Orca로 조회): 시험 메일 7통 모두 도착(시험용 송신기 5통 + 제품 송신기 2통). 제목은 `[격리 시험]`.

시험 환경: 심사용 사무소와 별개인 테스트 키(MID `bill_saapp6ndv`, IP 제한 없음). 접근 정책 변경 없음. 라이브 키·실제 금전 없음. 심사용 사무소의 49,900원 결제와 카드는 건드리지 않았다.

## 3. 실제 시험하지 못한 것과 이유

- authKey 기반 카드 등록 위젯, Toss 인증 콜백, 설치형 PWA 복귀, 카드 거절: 별도 테스트 사무소 계정이 필요하고 본인 인증이 필요하다. 격리 Orca 프로필에서 `https://app.sairo.agency/login`(카카오로 시작하기·이메일 로그인·회원가입)까지 열어 두었다. 토스 테스트 모드는 어떤 카드도 승인하므로(10만~1억 원 모두 DONE) 카드 거절은 재현되지 않는다. 가능한 실패 코드는 `BELOW_MINIMUM_AMOUNT`(1원), `ALREADY_REMOVED_BILLING_KEY`, `INVALID_BIRTH_DAY_FORMAT`.
- 이전 지원 결제는 운영에서 기능이 꺼져 있다(`sairo.migration.support-payment-enabled` 기본 false).

## 4. 알려진 비차단 사항

- `ALREADY_REMOVED_BILLING_KEY`가 실패 분류 `OTHER`로 처리돼 자동 재시도(1시간·3일·7일)가 잡힌다. 삭제된 빌링키는 재시도로 복구되지 않으므로 `CARD_UNUSABLE`로 분류하는 것이 맞다(기존 `FailureCategories` 동작, 이번 PR 범위 밖). 다음 PR 후보.
- 복구 메일은 한 점검에서 복구된 건수만큼 나간다. 순서가 뒤바뀌면 거짓 CRITICAL 1건이 남을 수 있다(운영자 해결 가능). 하루 2만 건을 넘으면 그날 대사가 실패하고 경보는 유지된다(콘솔 재실행 경로 없음, 현재 규모에서는 발생하지 않음).
- 이전 지원 결제 금액 대조는 기록 공백일 뿐 돈 문제가 아니며, 기능을 켤 때 함께 넣는다.

## 5. 배포 시 체크리스트 (승인 후)

1. `add-ops-alert-email-secret.sh`: `OPS_ALERT_EMAIL=<sairo-alerts 구독 주소> bash add-ops-alert-email-secret.sh`로 dry-run(키 `opsAlertEmail` 하나만 추가·기존 키 보존 확인) 후 `--apply`. 주소는 `sairo-alerts` SNS 구독 주소이며 최초 운영자 이메일과 같다(해시로 확인).
2. 배포 후 첫 대사: 심사용 사무소의 기존 결제가 `PG_ONLY`로 뜨면 거래 목록 접두사 형식 가정이 운영과 다른 것이다.
3. 배포 직후 `last-good-verified`가 새 이미지를 가리키는지, 헬스 3회 연속 통과 확인.

## 6. 롤백 준비 상태

- 구매 동의 라벨(`agency.sairo.purchase-consent-rule=reconsent-aware`)이 있는 이미지는 지금 `906a9e63…` 하나뿐이다. 그 이전 이미지는 12/01 00:00 KST 이후 배포 대상과 롤백 대상 모두에서 거부된다(우회 금지).
- #539 이미지는 Dockerfile이 같은 라벨을 넣으므로 배포 후 적격 이미지가 2개(새 것, `906a9e63…`)가 된다. #539에는 DB 마이그레이션이 없어(V43 그대로) `906a9e63…`로 롤백해도 스키마 호환 문제가 없다.
- ECR은 태그 이미지 30개까지 보존한다(현재 정확히 30개). 이후 푸시마다 가장 오래된 것부터 만료되므로 `906a9e63…`는 최소 29회 푸시 동안 남는다.
- 승인된 배포 직후가 무중단 롤백 훈련을 처음 할 수 있는 시점이다(블루/그린은 가용 메모리 900MB 이상 필요). 필수 롤백 가드를 우회하지 않는다.

## 7. 비용·설정 한눈에 (모두 승인 후 생성, 아직 생성하지 않음)

| 항목 | 설정 | 월 비용 |
|---|---|---|
| 헬스 확인 Lambda (`uptime-lambda/`) | 5분 주기, 대상 2개(사용자 서비스·API 헬스), 타임아웃 10초·즉시 재시도 1회, 연속 실패 2회부터 경보, 60분 재알림, 복구 알림 1회, 상태 저장 SSM 표준 파라미터, 로그 14일, IAM 최소 권한(SNS 토픽 1개·SSM 파라미터 1개·자기 로그 그룹), 스케줄은 `DISABLED`로 생성 | Lambda·EventBridge·SSM 무료 구간 내 약 $0, 자체 경보 2개 $0.20 |
| CloudTrail (`cloudtrail/`) | 다중 리전, 관리 이벤트만, 무결성 검증, S3 SSE-S3·퍼블릭 차단·버전 관리, 보관 400일 | 첫 사본 무료, S3 $0.02~$0.15 (추정) |
| EBS 스냅샷 | 점검 전 api 중지 후 1회 | 월 $1.5 이하 |
| 임시 RDS 복원 시험 | 복구 절차 실측 | 몇 센트 |
| Route 53 헬스 체크 | 생성하지 않음 | — |

Cloudflare 확인(사전 시험 완료): 이 PC에서 모니터와 같은 `User-Agent: sairo-uptime-monitor/1.0`으로 `https://api.sairo.agency/actuator/health`(Cloudflare 경유)가 200 `{"status":"UP"}`, `https://app.sairo.agency/`(Vercel)가 200이었다. AWS 출구 IP에서의 차단 여부는 실제 Lambda 없이는 알 수 없다. 안전한 절차: (a) 스택을 스케줄 `DISABLED`로 생성 → (b) `aws lambda invoke`로 수동 1회 실행해 결과 `checks.api.ok` 확인 → (c) 403/1020/챌린지면 Cloudflare WAF에 `X-Sairo-Monitor` 헤더 건너뛰기 규칙 추가 → (d) 정상이면 스케줄 활성화 → (e) 24시간 안정 확인 전까지 GitHub Uptime Watch 유지.

운영 점검(재부팅·Docker·containerd·RDS 패치·롤백 훈련)은 `ec2-rds-maintenance-runbook.md`를 따른다. 권장 시간은 토 12/05 04:30~06:00 KST, 예상 사용자 중단 25~45분(추정), 승인 전에는 실행하지 않는다.

## 8. 파일

- `uptime-lambda/`, `cloudtrail/`, `ec2-rds-maintenance-runbook.md`, `add-ops-alert-email-secret.sh`
- 시험 결과 텍스트 5개(위 표)
- 이 폴더는 `C:/Users/a/OneDrive/바탕 화면/국민대/창업/.evidence/be-final-closure-20261201/`에도 보존했다.
