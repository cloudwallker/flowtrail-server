CREATE TABLE IF NOT EXISTS receipt_inbox (
 run_id VARCHAR(36) NOT NULL, node_id VARCHAR(40) NOT NULL,
 state VARCHAR(24) NOT NULL, receipt_id VARCHAR(100),
 signer VARCHAR(64), response_hash VARCHAR(64), receipt_json MEDIUMTEXT,
 updated_at TIMESTAMP(6) NOT NULL,
 PRIMARY KEY(run_id,node_id),
 FOREIGN KEY(run_id,node_id) REFERENCES external_operation(run_id,node_id) ON DELETE CASCADE
);
CREATE INDEX idx_receipt_ready ON receipt_inbox(state, signer, updated_at);
