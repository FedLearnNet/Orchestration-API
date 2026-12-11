INSERT INTO container_run_images
(id, name, removed, local_only, registry, last_checked, created_at, updated_at)
VALUES (1, 'nginx:latest', false, false, 'private', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
       (2, 'redis:6.2', false, false, 'private', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
       (3, 'postgres:13', false, false, 'private', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);

INSERT INTO container_runs
(id, name, type, image_id, container_id, status, removed, created_at, updated_at)
VALUES (1, 'nginx-run-001', 'APP', 1, 'container-abc123', 'STARTED', false, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
       (2, 'redis-run-002', 'WORKFLOW_NODE', 2, 'container-def456', 'FAILED', true, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
       (3, 'postgres-run-003', 'PIPELINE', 3, 'container-ghi789', 'COMPLETED', true, CURRENT_TIMESTAMP,
        CURRENT_TIMESTAMP);

INSERT INTO container_logs
(log, container_run_id, created_at, updated_at)
VALUES
    -- Logs für Run 1 (ID = 1)
    ('Initializing container environment',        1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    ('Started workflow step 1',                   1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    ('Completed workflow step 1 successfully',    1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),

    -- Logs für Run 2 (ID = 2)
    ('Pulling image from registry',               2, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    ('Encountered error during startup',          2, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    ('Retrying workflow step 2',                  2,
     CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),

    -- Logs für Run 3 (ID = 3)
    ('Verifying configuration parameters',        3, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    ('Executing database migrations',             3, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    ('Container finished with warnings',          3, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);


ALTER TABLE container_run_images
    ALTER COLUMN id RESTART WITH 6;
ALTER TABLE container_runs
    ALTER COLUMN id RESTART WITH 6;
ALTER TABLE container_logs
    ALTER COLUMN id RESTART WITH 11;
