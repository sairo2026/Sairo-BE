SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.property ADD COLUMN building_name character varying(100);

COMMENT ON COLUMN public.property.building_name IS '건물명. 주소와 별도로 직접 입력하며 없으면 비운다.';
