-- Product Factory kent alleen nog Agent Runtime v2. Een taak die nog via de verwijderde v1-route
-- openstaat kan niet meer worden ingediend of gereconcilieerd; sluit haar daarom definitief af, zodat
-- zij niet onzichtbaar blijft hangen. Afgeronde v1-taken blijven als historie ongewijzigd staan.
INSERT INTO pf_ai_task_result(task_id, status, artifacts_json, error_code, safe_message, completed_at)
SELECT t.id, 'FAILED', '[]', 'RUNTIME_V1_REMOVED', 'De Agent Runtime v1-route is verwijderd; start de taak opnieuw.', CURRENT_TIMESTAMP
FROM pf_ai_task t
JOIN pf_ai_runtime_outbox o ON o.task_id = t.id
WHERE o.api_version = 'v1'
  AND t.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
  AND NOT EXISTS (SELECT 1 FROM pf_ai_task_result r WHERE r.task_id = t.id);

UPDATE pf_ai_task
SET status = 'FAILED',
    error_code = 'RUNTIME_V1_REMOVED',
    safe_error_message = 'De Agent Runtime v1-route is verwijderd; start de taak opnieuw.',
    updated_at = CURRENT_TIMESTAMP
WHERE status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
  AND EXISTS (SELECT 1 FROM pf_ai_runtime_outbox o WHERE o.task_id = pf_ai_task.id AND o.api_version = 'v1');

UPDATE pf_ai_runtime_outbox
SET dispatch_state = 'REJECTED', retry_after = NULL, updated_at = CURRENT_TIMESTAMP
WHERE api_version = 'v1' AND dispatched_at IS NULL AND dispatch_state NOT IN ('CANCELLED', 'REJECTED');

ALTER TABLE pf_ai_runtime_outbox ALTER COLUMN api_version SET DEFAULT 'v2';
