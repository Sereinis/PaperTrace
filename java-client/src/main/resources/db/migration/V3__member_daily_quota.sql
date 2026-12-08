CREATE TABLE member_quota_use (
    member_id uuid NOT NULL REFERENCES workbench_member(id) ON DELETE CASCADE,
    quota_day date NOT NULL,
    operation varchar(8) NOT NULL CHECK (operation IN ('QUESTION', 'REPORT', 'UPLOAD')),
    request_id uuid NOT NULL,
    report_fingerprint varchar(64),
    PRIMARY KEY (member_id, quota_day, operation, request_id),
    CHECK ((operation = 'REPORT' AND report_fingerprint IS NOT NULL
            AND report_fingerprint ~ '^[0-9a-f]{64}$')
        OR (operation <> 'REPORT' AND report_fingerprint IS NULL))
);
