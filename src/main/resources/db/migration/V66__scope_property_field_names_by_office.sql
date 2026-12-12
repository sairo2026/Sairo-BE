-- 시스템 정의와 사무소별 사용자 정의 이름의 유일성을 각각 보장한다.
-- 서비스는 사용자에게 표시되는 시스템 이름의 재사용도 금지한다.
SET LOCAL lock_timeout = '5s';

CREATE UNIQUE INDEX uq_property_custom_field_system_name
    ON property_custom_field_definition (category_id, field_name)
    WHERE office_id IS NULL;

CREATE UNIQUE INDEX uq_property_custom_field_office_name
    ON property_custom_field_definition (category_id, office_id, field_name)
    WHERE office_id IS NOT NULL;

ALTER TABLE property_custom_field_definition
    DROP CONSTRAINT property_custom_field_definition_category_id_field_name_key;
