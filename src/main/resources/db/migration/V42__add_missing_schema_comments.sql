-- 정본 스키마 문서에만 있던 테이블·컬럼·인덱스 설명을 운영 스키마에 더한다.
-- V33·V35·V36·V37이 만든 객체의 설명과 V36·V37에서 의미가 넓어진 동의 기록 두 컬럼의 설명을 정본 문구로 맞춘다.
-- COMMENT만 바꾼다. 테이블·컬럼·제약·인덱스 구조와 행 데이터는 바꾸지 않는다.

-- promotion_campaign
COMMENT ON TABLE promotion_campaign IS '무료 프로모션 캠페인이다. 결제담당 운영자가 DRAFT로 만들고 만든 사람과 다른 결제담당이 ACTIVE로 승인하며 ENDED는 신규 지급만 닫는다. 이미 지급한 무료 기간은 캠페인을 끝내도 회수하지 않는다. 무료 프로모션은 카드 승인이 아닌 내부 서비스 제공 기록이다';
COMMENT ON COLUMN promotion_campaign.id IS '캠페인 내부 식별자';
COMMENT ON COLUMN promotion_campaign.name IS '캠페인 이름이다. 운영자 화면과 대표의 무료 이용 내역에 보인다';
COMMENT ON COLUMN promotion_campaign.code IS '캠페인 코드다. 서비스 계층은 영문 대문자, 숫자, 밑줄, 하이픈 4자에서 40자만 받는다. 셀프 사용 캠페인은 16자 이상이어야 하고 화면에는 끝 4자리만 보인다';
COMMENT ON COLUMN promotion_campaign.application_starts_at IS '지급 가능 기간의 시작 시각이다. 지급 시각이 이 시각 이상이어야 한다';
COMMENT ON COLUMN promotion_campaign.application_ends_at IS '지급 가능 기간의 종료 시각이다. 지급 시각이 이 시각 미만이어야 한다';
COMMENT ON COLUMN promotion_campaign.free_months IS '무료 제공 개월 수다. 1에서 120 사이다. 서비스 계층은 캠페인을 만들 때 반드시 받는다';
COMMENT ON COLUMN promotion_campaign.status IS 'DRAFT는 승인 전, ACTIVE는 지급 가능, ENDED는 신규 지급 종료다';
COMMENT ON COLUMN promotion_campaign.max_offices IS '지급할 수 있는 사무소 수의 상한이다. 비어 있으면 상한이 없다. 셀프 사용 캠페인은 반드시 있다';
COMMENT ON COLUMN promotion_campaign.created_by_operator_id IS '캠페인을 만든 결제담당 운영자';
COMMENT ON COLUMN promotion_campaign.activated_by_operator_id IS '캠페인을 ACTIVE로 승인한 결제담당 운영자다. 만든 운영자와 달라야 하고 DRAFT가 아니면 반드시 있다';
COMMENT ON COLUMN promotion_campaign.created_at IS '캠페인 생성 일시';
COMMENT ON COLUMN promotion_campaign.self_redeemable IS '대표가 코드를 입력해 자기 사무소에 직접 적용할 수 있는지다. 기본값은 false이며 V35 이전 캠페인은 운영자 지급 전용으로 남는다. true이면 max_offices와 16자 이상의 code가 있어야 한다';

-- subscription
COMMENT ON COLUMN subscription.promotion_campaign_id IS '무료 프로모션으로 체험 상태가 된 구독의 근거 캠페인이다. 프로모션 지급이 구독을 TRIAL로 바꿀 때 채우고 체험 이벤트로 체험을 시작하면 비운다. 상태가 TRIAL이면 trial_event_id와 이 값 중 하나 이상이 있어야 한다';

-- promotion_grant
COMMENT ON TABLE promotion_grant IS '캠페인을 사무소 구독에 지급한 한 건이다. 운영자 지급이나 대표의 코드 셀프 사용으로 만들며 구독이 PRE_PAYMENT이고 청구서가 하나도 없을 때만 만든다. 지급하면 구독을 TRIAL로 바꾸고 무료 종료 시각을 첫 청구 예정 시각으로 둔다. 사무소당 진행 중인 지급은 하나다';
COMMENT ON COLUMN promotion_grant.id IS '지급 내부 식별자';
COMMENT ON COLUMN promotion_grant.campaign_id IS '지급 근거 캠페인';
COMMENT ON COLUMN promotion_grant.office_id IS '지급받은 사무소';
COMMENT ON COLUMN promotion_grant.subscription_id IS '무료 기간을 적용한 사무소 구독';
COMMENT ON COLUMN promotion_grant.status IS 'ACTIVE는 무료 진행, SUSPENDED는 인증 중단으로 월 기록을 멈춘 상태, RECONCILIATION_REQUIRED는 월 기록이 하루 넘게 밀려 운영자 대사가 필요한 상태, CONVERSION_PENDING은 무료가 끝나 구독을 PRE_PAYMENT로 넘긴 상태, CANCELLED는 해지 효력 발생, REVOKED는 운영자 회수, ENDED는 사무소 종료나 구독 종료, 인증 복구 기한 만료다';
COMMENT ON COLUMN promotion_grant.starts_at IS '무료 시작 시각이다. 지급 시각이다';
COMMENT ON COLUMN promotion_grant.free_ends_at IS '무료 종료 시각이다. 시작 시각에서 캠페인의 무료 개월 수만큼 월 경계를 더한 시각이다';
COMMENT ON COLUMN promotion_grant.billing_anchor_at IS '월 기록 경계를 계산하는 기준 시각이다. 지급할 때 시작 시각으로 둔다';
COMMENT ON COLUMN promotion_grant.next_period_start IS '다음에 기록할 무료 월 기간의 시작 시각이다. 월 기록을 만들 때마다 그 기간의 종료 시각으로 옮긴다';
COMMENT ON COLUMN promotion_grant.granted_by_operator_id IS '운영자 지급일 때 지급한 결제담당 운영자다. redeemed_by_membership_id와 정확히 하나만 값이 있다';
COMMENT ON COLUMN promotion_grant.ended_at IS '지급이 진행 상태를 벗어난 시각이다';
COMMENT ON COLUMN promotion_grant.created_at IS '지급 기록 생성 일시';
COMMENT ON COLUMN promotion_grant.version IS '지급 행의 변경 버전이다. 상태나 다음 기간 시작을 바꿀 때마다 1씩 늘린다';
COMMENT ON COLUMN promotion_grant.redeemed_by_membership_id IS '대표가 코드로 직접 적용했을 때 그 대표의 소속이다. 같은 사무소의 소속이어야 하며 granted_by_operator_id와 정확히 하나만 값이 있다';
COMMENT ON INDEX ix_promotion_grant_due IS '월 기록 배치가 다음 기간 시작이 지난 ACTIVE 지급을 찾는 인덱스다';
COMMENT ON INDEX uq_promotion_grant_live_office IS '사무소당 ACTIVE, SUSPENDED, RECONCILIATION_REQUIRED 지급을 하나로 제한하는 인덱스다';

-- promotion_period
COMMENT ON TABLE promotion_period IS '무료 프로모션의 월 기간마다 남기는 무료 제공 원장이다. 정가와 같은 금액을 할인하고 청구 금액은 항상 0이다. 이 기간에는 청구서를 만들지 않으며 같은 구독과 기간 시작의 행은 하나다';
COMMENT ON COLUMN promotion_period.id IS '무료 기간 기록 내부 식별자';
COMMENT ON COLUMN promotion_period.grant_id IS '이 기간을 만든 지급';
COMMENT ON COLUMN promotion_period.office_id IS '무료 기간을 받은 사무소';
COMMENT ON COLUMN promotion_period.subscription_id IS '무료 기간을 적용한 구독';
COMMENT ON COLUMN promotion_period.period_start IS '무료 월 기간의 시작 시각';
COMMENT ON COLUMN promotion_period.period_end IS '무료 월 기간의 종료 시각이다. 다음 월 경계와 무료 종료 시각 가운데 이른 시각이다';
COMMENT ON COLUMN promotion_period.list_amount IS '이 기간에 적용했을 VAT 포함 정가 원화다. 기간 시작 시각의 요금표와 인원으로 계산한다';
COMMENT ON COLUMN promotion_period.discount_amount IS '무료로 제공한 할인 금액 원화다. 정가와 같아야 한다';
COMMENT ON COLUMN promotion_period.charged_amount IS '청구 금액 원화다. 항상 0이다';
COMMENT ON COLUMN promotion_period.price_version IS '정가 계산에 쓴 요금표 버전';
COMMENT ON COLUMN promotion_period.member_count_snapshot IS '정가 계산에 쓴 과금 인원이다. 자동 기록은 기록 시점 인원이고 대사 기록은 운영자가 확인한 그 기간의 인원이다';
COMMENT ON COLUMN promotion_period.office_name_snapshot IS '기록 시점의 사무소 이름';
COMMENT ON COLUMN promotion_period.plan_snapshot IS '기록 시점의 구독 요금제';
COMMENT ON COLUMN promotion_period.record_source IS 'AUTOMATIC은 월 기록 배치가 만든 기록, RECONCILED는 밀린 기간을 운영자가 대사해 만든 기록이다';
COMMENT ON COLUMN promotion_period.reconciled_by_operator_id IS '대사 기록을 만든 결제담당 운영자다. record_source가 RECONCILED이면 반드시 있다';
COMMENT ON COLUMN promotion_period.reconciliation_reason IS '대사 사유다. 서비스 계층은 10자에서 500자를 받는다. record_source가 RECONCILED이면 반드시 있다';
COMMENT ON COLUMN promotion_period.created_at IS '기록 생성 일시';
COMMENT ON INDEX ix_promotion_period_office_date IS '사무소별 무료 이용 내역을 최근 기간부터 읽는 인덱스다';

-- customer_visit_preference
COMMENT ON TABLE customer_visit_preference IS '고객이 방문 링크에서 직접 저장한 기본 방문 선호다. 같은 사무소의 다음 방문 요청 화면에 기본값으로만 보이며 실제 가능한 날짜와 시간은 요청마다 고객이 다시 확인한다. 사무소와 고객 조합당 한 행이고 다른 사무소와 공유하지 않는다. 고객 행을 지우면 함께 지운다. 보관 기한이나 고객 보유기한 가운데 이른 날이 지나면 파기 배치가 지운다';
COMMENT ON COLUMN customer_visit_preference.id IS '선호 내부 식별자';
COMMENT ON COLUMN customer_visit_preference.office_id IS '선호를 관리하는 사무소다. 방문 요청을 보낸 사무소다';
COMMENT ON COLUMN customer_visit_preference.customer_id IS '선호를 저장한 고객';
COMMENT ON COLUMN customer_visit_preference.preferred_weekdays IS '선호 요일이다. MONDAY부터 SUNDAY까지의 요일 이름을 쉼표로 이어 저장하며 고르지 않았거나 삭제했으면 빈 문자열이다';
COMMENT ON COLUMN customer_visit_preference.preferred_start_time IS '선호 시간대의 시작 시각이다. 종료 시각과 함께 있거나 함께 비어 있다';
COMMENT ON COLUMN customer_visit_preference.preferred_end_time IS '선호 시간대의 종료 시각이다. 시작 시각보다 늦어야 한다';
COMMENT ON COLUMN customer_visit_preference.active IS '선호가 유효한지다. 고객이 삭제하면 false로 두고 요일과 시간대를 비운다';
COMMENT ON COLUMN customer_visit_preference.retention_until IS '선호 보관 기한이다. 저장할 때 방문 링크 보관 기한과 고객 보유기한 가운데 이른 날로 정한다';
COMMENT ON COLUMN customer_visit_preference.confirmed_at IS '고객이 선호를 마지막으로 저장한 시각';
COMMENT ON COLUMN customer_visit_preference.updated_at IS '마지막 변경 시각이다. 삭제도 포함한다';
COMMENT ON COLUMN customer_visit_preference.version IS '낙관적 잠금 버전이다. 저장과 삭제 요청은 고객 화면이 받은 버전과 같아야 한다';

-- consent_guest_notice_ack
COMMENT ON COLUMN consent_guest_notice_ack.action_type IS '제출한 동작이다. 조건 저장, 시간 제출, 신청 선택, 권리 요청 접수, 방문 평가 제출, 선호 중개사 지정, 승인자 계정 만들기, 고객 기본 방문 선호 저장(PREFERENCE_SAVE) 중 하나다';
COMMENT ON COLUMN consent_guest_notice_ack.resource_version IS '제출로 만들어진 조건 버전이나 응답 버전이다. 고객 기본 방문 선호 저장에서는 저장 뒤 선호 행의 버전이다. 해당하는 값이 없으면 비운다';
COMMENT ON COLUMN consent_guest_notice_ack.supplemental_notice_version IS '고객 기본 방문 선호 저장 때 화면에 함께 보인 선호 수집 추가 안내의 버전이다. action_type이 PREFERENCE_SAVE이면 반드시 있고 다른 동작에서는 비운다';
COMMENT ON COLUMN consent_guest_notice_ack.supplemental_notice_hash IS '선호 수집 추가 안내 본문을 UTF-8로 인코딩한 SHA-256 16진수 값이다. action_type이 PREFERENCE_SAVE이면 반드시 있고 다른 동작에서는 비운다';
