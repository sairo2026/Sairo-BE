SET LOCAL lock_timeout = '3s';

ALTER TABLE public.office ADD COLUMN business_contact_phone varchar(30);

ALTER TABLE public.app_user ADD COLUMN signup_privacy_version varchar(20);

COMMENT ON COLUMN public.app_user.signup_privacy_version IS '가입한 순간 약관 목록에 게시된 개인정보처리방침 판이다. 동의가 아니라 안내 기록이며 이전 가입자는 비어 있다';

COMMENT ON COLUMN public.office.business_contact_phone IS '고객과 승인자에게 보이는 사무소 업무 연락처다. 값이 없으면 대표 연락처를 보인다';
