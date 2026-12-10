-- Edited reflections re-score V2 capabilities (PROBLEM_LOG 079).
-- One row per growth record: a student editing the same reflection several times is merged into
-- one correction (process_after moves on every edit), and each record is corrected at most
-- three times a Tokyo day; extra edits wait for the next day instead of being dropped.
CREATE TABLE capability_reflection_corrections (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    record_id BIGINT NOT NULL,
    user_id VARCHAR(80) NOT NULL,
    -- WAITING: edited, waiting for the quiet period or the next day
    -- DISPATCHED: re-assessment sent, V2 has not answered yet
    -- DONE: V2 corrected the scores, or found nothing to correct
    -- DEFERRED: a promotion review is open on an affected bucket; tried again later
    status VARCHAR(16) NOT NULL,
    process_after DATETIME(6) NOT NULL,
    -- Corrections dispatched on day_key (Asia/Tokyo).
    day_key DATE,
    day_count INT NOT NULL DEFAULT 0,
    total_count INT NOT NULL DEFAULT 0,
    last_outcome VARCHAR(300),
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    CONSTRAINT uk_capability_correction_record UNIQUE (record_id),
    INDEX idx_capability_correction_due (status, process_after)
);
