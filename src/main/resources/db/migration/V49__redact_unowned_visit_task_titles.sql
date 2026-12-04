CREATE FUNCTION redact_unowned_visit_task_title() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.source_type = 'VISIT' AND NEW.related_property_id IS NULL THEN
        NEW.title := '방문 안내';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER redact_unowned_visit_task_title
BEFORE INSERT OR UPDATE OF title, source_type, related_property_id ON task
FOR EACH ROW EXECUTE FUNCTION redact_unowned_visit_task_title();

UPDATE task
SET title = '방문 안내'
WHERE source_type = 'VISIT' AND related_property_id IS NULL
  AND title IS DISTINCT FROM '방문 안내';
