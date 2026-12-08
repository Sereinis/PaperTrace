CREATE TABLE workbench_member (
    id uuid PRIMARY KEY,
    username varchar(64) NOT NULL UNIQUE CHECK (username ~ '^[A-Za-z0-9_.-]+$'),
    password_hash varchar(60) NOT NULL CHECK (char_length(password_hash) = 60)
);

ALTER TABLE upload_task DROP CONSTRAINT upload_task_document_id_check;
ALTER TABLE upload_task ALTER COLUMN document_id TYPE varchar(101);
ALTER TABLE upload_task ADD COLUMN member_id uuid REFERENCES workbench_member(id);
ALTER TABLE upload_task ADD CONSTRAINT upload_task_workspace_identity CHECK (
    CASE WHEN member_id IS NULL THEN document_id ~ '^pdf_[0-9a-f]{64}$'
         ELSE document_id ~ '^pdf_[0-9a-f]{64}_[0-9a-f]{32}$'
              AND right(document_id, 32) = replace(member_id::text, '-', '')
    END
);
CREATE INDEX upload_task_workspace_idx ON upload_task (member_id, document_id);
