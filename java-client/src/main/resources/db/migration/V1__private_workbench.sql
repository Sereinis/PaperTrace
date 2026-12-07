CREATE TABLE workbench_admin (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    username varchar(64) NOT NULL CHECK (username ~ '^[A-Za-z0-9_.-]+$'),
    password_hash varchar(60) NOT NULL CHECK (char_length(password_hash) = 60)
);

CREATE TABLE upload_task (
    document_id varchar(68) PRIMARY KEY CHECK (document_id ~ '^pdf_[0-9a-f]{64}$'),
    file_name varchar(180) NOT NULL,
    status varchar(10) NOT NULL CHECK (status IN ('queued', 'processing', 'ready', 'failed')),
    error_code text,
    chunk_count bigint NOT NULL CHECK (chunk_count BETWEEN 0 AND 300)
);
