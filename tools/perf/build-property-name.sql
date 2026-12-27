-- 합성 시드를 적재한 PostgreSQL 17의 일회용 복제본에서 실행한다. 시험용 추가 색인은 배포·Flyway·롤백 이미지에 포함되지 않는다. 운영 DB에서는 실행하지 않는다.
-- 1. 같은 시드에서 기준 DB와 후보 DB를 분리한다. 기준 DB에는 색인을 추가하지 않는다.
-- 2. 후보 DB에 아래 빌드를 실행한다. 전용 psql 세션에서 동시 생성하고 정의까지 검증한다. 단일 트랜잭션 옵션을 사용하지 않는다.
-- 3. 두 DB에서 같은 조건으로 이름순 첫 쪽·다음 쪽·이전 쪽·마지막 쪽을 키워드 유무별로 대조한다. 응답 순서와 p95 500ms, 실행계획의 색인 사용을 각각 확인한다.
-- psql -X -v ON_ERROR_STOP=1 -v isolated_perf=1 -d sairo_trial_2 -f tools/perf/build-property-name.sql
-- psql -X -v ON_ERROR_STOP=1 -v isolated_perf=1 -d sairo_trial_2 -f tools/perf/verify-property-name.sql
-- 대상 이름은 `sairo_trial_숫자`, `perf_`로 시작하는 시험 DB 또는 합성 템플릿 `sairo`로 제한한다. 모든 사무소가 합성 시드에 속해야 한다. 템플릿에 적용하면 이후 복제본에도 두 색인이 포함된다. 빌드를 다시 실행하면 같은 매물 테이블에서 생성에 실패한 해당 이름의 무효 색인만 정리한다.

\ir require-property-fixture.sql

-- Dedicated psql session, outside any transaction. Retry only incomplete indexes on this table.
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('perf.property_office_name_lists', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('ix_property_office_name_active', 'ix_property_office_name_archived')
  AND c.relnamespace = 'public'::regnamespace
  AND i.indrelid = 'public.property'::regclass
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_active
    ON public.property (office_id, name, id DESC)
    WHERE deleted_at IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_name_archived
    ON public.property (office_id, name, id DESC)
    WHERE deleted_at IS NOT NULL;

SELECT pg_advisory_unlock(hashtextextended('perf.property_office_name_lists', 0));

\ir verify-property-name.sql
