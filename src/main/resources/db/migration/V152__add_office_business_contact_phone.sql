SET LOCAL lock_timeout = '3s';

ALTER TABLE public.office ADD COLUMN business_contact_phone varchar(30);

COMMENT ON COLUMN public.office.business_contact_phone IS '고객과 승인자에게 보이는 사무소 업무 연락처다. 값이 없으면 대표 연락처를 보인다';
