-- 이용약관, 개인정보처리방침, 구독·결제 약관 구독 구매 동의의 1.1 시행 시각을 2026-12-01 00:00 KST로 앞당겨 1.1을 바로 시행한다.
-- 1.0은 직전 버전으로 남기고, 1.1은 다시 동의를 받지 않는 개정으로 둔다.
-- 지금까지의 1.0 동의는 내부 시험용 사무소의 것뿐이라 시행 시각을 앞당겨도 다시 동의를 받아야 할 실고객이 없다.
-- V30, V31, V32는 이미 적용된 파일이라 고치지 않고 이 파일에서 바꾼다.
-- 이미 같은 시각인 행은 바꾸지 않아 몇 번을 적용해도 결과가 같다.
UPDATE terms_catalog
SET effective_at = TIMESTAMPTZ '2026-12-01 00:00:00+09'
WHERE terms_code IN ('TOS', 'PRIVACY', 'SUBSCRIPTION_PURCHASE')
  AND terms_version = '1.1'
  AND effective_at IS DISTINCT FROM TIMESTAMPTZ '2026-12-01 00:00:00+09';
