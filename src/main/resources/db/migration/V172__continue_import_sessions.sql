SET LOCAL lock_timeout = '3s';

ALTER TABLE public.import_session
    ADD COLUMN run_skipped_batch_ids bigint[],
    ADD COLUMN run_skip_reasons text[],
    ADD COLUMN run_skip_generation bigint;

COMMENT ON COLUMN public.import_session.run_skipped_batch_ids IS '이번 실행에서 시작하지 못해 건너뛴 파일이다. run_skip_generation이 run_generation과 같을 때만 이번 실행의 것이다';
COMMENT ON COLUMN public.import_session.run_skip_reasons IS '건너뛴 까닭이다. run_skipped_batch_ids와 순서가 같다';
COMMENT ON COLUMN public.import_session.run_skip_generation IS '건너뛴 파일을 적은 실행 번호다. 이 열을 모르는 예전 서버가 다시 실행하면 번호가 달라져 지난 기록을 쓰지 않는다';
