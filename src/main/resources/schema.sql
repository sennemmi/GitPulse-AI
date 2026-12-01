CREATE TABLE IF NOT EXISTS task_record (
    task_id VARCHAR(64) NOT NULL,
    intent VARCHAR(64),
    repo_hint VARCHAR(255),
    status VARCHAR(32) NOT NULL,
    result_data TEXT,
    error_msg TEXT,
    user_message TEXT,
    idempotency_key VARCHAR(64),
    execution_attempt INT NOT NULL DEFAULT 0,
    lease_until DATETIME(6),
    create_time DATETIME(6),
    update_time DATETIME(6),
    PRIMARY KEY (task_id),
    UNIQUE KEY uk_task_idempotency (idempotency_key),
    KEY idx_task_status (status),
    KEY idx_task_update_time (update_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS repo_analysis_record (
    repo_name VARCHAR(255) NOT NULL,
    analysis_json TEXT NOT NULL,
    analysis_version VARCHAR(64),
    analyzed_at DATETIME(6),
    PRIMARY KEY (repo_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS outbox_message (
    id BIGINT NOT NULL AUTO_INCREMENT,
    task_id VARCHAR(64) NOT NULL,
    intent VARCHAR(64),
    repo_hint VARCHAR(255),
    expected_task_attempt INT NOT NULL,
    status VARCHAR(16) NOT NULL,
    send_attempts INT NOT NULL,
    next_attempt_at DATETIME(6) NOT NULL,
    last_error TEXT,
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_task_attempt (task_id, expected_task_attempt),
    KEY idx_outbox_due (status, next_attempt_at, id),
    CONSTRAINT fk_outbox_task FOREIGN KEY (task_id) REFERENCES task_record (task_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Existing MySQL installations also run this script before Hibernate validates the schema.
SET @gitpulse_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'task_record' AND COLUMN_NAME = 'idempotency_key'), 'SELECT 1',
    'ALTER TABLE task_record ADD COLUMN idempotency_key VARCHAR(64), ADD UNIQUE KEY uk_task_idempotency (idempotency_key)');
PREPARE gitpulse_migration FROM @gitpulse_ddl;
EXECUTE gitpulse_migration;
DEALLOCATE PREPARE gitpulse_migration;

SET @gitpulse_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'task_record' AND COLUMN_NAME = 'execution_attempt'), 'SELECT 1',
    'ALTER TABLE task_record ADD COLUMN execution_attempt INT NOT NULL DEFAULT 0, ADD COLUMN lease_until DATETIME(6)');
PREPARE gitpulse_migration FROM @gitpulse_ddl;
EXECUTE gitpulse_migration;
DEALLOCATE PREPARE gitpulse_migration;

SET @gitpulse_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'repo_analysis_record' AND COLUMN_NAME = 'analyzed_at'), 'SELECT 1',
    'ALTER TABLE repo_analysis_record ADD COLUMN analyzed_at DATETIME(6), ADD COLUMN analysis_version VARCHAR(64)');
PREPARE gitpulse_migration FROM @gitpulse_ddl;
EXECUTE gitpulse_migration;
DEALLOCATE PREPARE gitpulse_migration;

-- Recover pre-Outbox submissions that were committed before publication.
INSERT INTO outbox_message (task_id, intent, repo_hint, expected_task_attempt, status, send_attempts, next_attempt_at)
SELECT t.task_id, t.intent, t.repo_hint, 0, 'PENDING', 0, '1970-01-01 00:00:00'
FROM task_record t
WHERE t.status = 'PENDING' AND t.execution_attempt = 0
  AND NOT EXISTS (SELECT 1 FROM outbox_message m WHERE m.task_id = t.task_id AND m.expected_task_attempt = 0)
ON DUPLICATE KEY UPDATE id = outbox_message.id;

CREATE TABLE IF NOT EXISTS radar_watch (
    id BIGINT NOT NULL AUTO_INCREMENT,
    repo_name VARCHAR(255) NOT NULL,
    display_name VARCHAR(255),
    template_json TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_time DATETIME(6),
    updated_time DATETIME(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_radar_watch_repo_name (repo_name),
    KEY idx_radar_watch_enabled (enabled),
    KEY idx_radar_watch_updated_time (updated_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS radar_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT,
    watch_id BIGINT NOT NULL,
    repo_name VARCHAR(255) NOT NULL,
    score INT,
    decision VARCHAR(32),
    summary TEXT,
    source_revision VARCHAR(128),
    metrics_json TEXT NOT NULL,
    criteria_scores_json TEXT NOT NULL,
    evidence_json TEXT NOT NULL,
    created_time DATETIME(6),
    PRIMARY KEY (id),
    KEY idx_radar_snapshot_watch_time (watch_id, created_time),
    KEY idx_radar_snapshot_repo_time (repo_name, created_time),
    CONSTRAINT fk_radar_snapshot_watch
        FOREIGN KEY (watch_id) REFERENCES radar_watch (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
