CREATE TABLE IF NOT EXISTS state(id TINYINT PRIMARY KEY,payload LONGTEXT NULL) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS order_editor_requests(
  actor_name VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  order_id VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  operation VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  result LONGTEXT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY(actor_name,request_id),INDEX editor_order_lookup(order_id,actor_name)
) ENGINE=InnoDB;
-- Store the exact JSON_UNQUOTE result once per write, including direct SQL imports.
-- LONGTEXT preserves unusual legacy revisions without truncation or numeric coercion.
SET @state_has_revision_value = EXISTS(
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='state' AND column_name='revision_value'
);
SET @state_revision_migration = IF(@state_has_revision_value, 'DO 0',
  'ALTER TABLE state ADD COLUMN revision_value LONGTEXT GENERATED ALWAYS AS (CASE WHEN JSON_VALID(payload) THEN JSON_UNQUOTE(JSON_EXTRACT(payload,''$.revision'')) ELSE NULL END) STORED'
);
PREPARE state_revision_migration_stmt FROM @state_revision_migration;
EXECUTE state_revision_migration_stmt;
DEALLOCATE PREPARE state_revision_migration_stmt;
CREATE TABLE IF NOT EXISTS jst_shipments(order_id VARCHAR(191) PRIMARY KEY,payload LONGTEXT NOT NULL,updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,INDEX jst_updated(updated_at)) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS jst_credit_pushes(order_id VARCHAR(191) PRIMARY KEY,payload LONGTEXT NOT NULL,updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),INDEX jst_credit_push_updated(updated_at)) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS jst_document_sales(
  environment VARCHAR(16) NOT NULL,
  order_id VARCHAR(191) NOT NULL,
  shop_id VARCHAR(19) NOT NULL,
  o_id VARCHAR(19) NOT NULL,
  so_id VARCHAR(191) NOT NULL,
  sale_metadata JSON NULL,
  PRIMARY KEY(environment,order_id,o_id),
  UNIQUE KEY jst_document_sales_o_id(environment,o_id),
  UNIQUE KEY jst_document_sales_so_id(environment,shop_id,so_id)
) ENGINE=InnoDB;
SET @jst_sales_primary_contains_o_id = EXISTS(
  SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
    AND table_name='jst_document_sales' AND index_name='PRIMARY' AND column_name='o_id'
);
SET @jst_sales_has_metadata = EXISTS(
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='jst_document_sales' AND column_name='sale_metadata'
);
SET @jst_sales_changes = CONCAT_WS(', ',
  IF(@jst_sales_primary_contains_o_id, NULL, 'DROP PRIMARY KEY, ADD PRIMARY KEY(environment,order_id,o_id)'),
  IF(@jst_sales_has_metadata, NULL, 'ADD COLUMN sale_metadata JSON NULL')
);
SET @jst_sales_migration = IF(@jst_sales_changes='', 'DO 0', CONCAT('ALTER TABLE jst_document_sales ', @jst_sales_changes));
PREPARE jst_sales_migration_stmt FROM @jst_sales_migration;
EXECUTE jst_sales_migration_stmt;
DEALLOCATE PREPARE jst_sales_migration_stmt;
CREATE TABLE IF NOT EXISTS jst_document_purchases(
  environment VARCHAR(16) NOT NULL,
  order_id VARCHAR(191) NOT NULL,
  po_id VARCHAR(19) NOT NULL,
  PRIMARY KEY(environment,order_id,po_id)
) ENGINE=InnoDB;
INSERT IGNORE INTO state(id,payload) VALUES(1,NULL);
CREATE TABLE IF NOT EXISTS order_number_reservations(
  actor_name VARCHAR(191) COLLATE utf8mb4_bin NOT NULL,
  scope VARCHAR(16) COLLATE utf8mb4_bin NOT NULL,
  request_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  number_day DATE NOT NULL,
  sequence_no BIGINT NOT NULL,
  order_number VARCHAR(32) COLLATE utf8mb4_bin NOT NULL,
  order_id VARCHAR(191) COLLATE utf8mb4_bin NOT NULL,
  consumed BOOLEAN NOT NULL DEFAULT FALSE,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY(actor_name,scope,request_id),
  UNIQUE KEY order_number_unique(order_number),
  UNIQUE KEY order_number_day_sequence(number_day,sequence_no),
  UNIQUE KEY order_number_order_id(order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS receipts(seq BIGINT AUTO_INCREMENT PRIMARY KEY,id VARCHAR(64) NOT NULL UNIQUE,payload LONGTEXT NOT NULL) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS users(name VARCHAR(191) PRIMARY KEY,salt VARCHAR(64) NOT NULL,password VARCHAR(128) NOT NULL,role VARCHAR(32) NOT NULL) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS audit(seq BIGINT AUTO_INCREMENT PRIMARY KEY,id VARCHAR(64) NOT NULL UNIQUE,payload LONGTEXT NOT NULL) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS roles(name VARCHAR(32) PRIMARY KEY,description VARCHAR(255) NOT NULL,permissions JSON NOT NULL,builtin BOOLEAN NOT NULL DEFAULT FALSE) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS departments(id VARCHAR(64) PRIMARY KEY,name VARCHAR(100) NOT NULL,parent_id VARCHAR(64) NULL,manager VARCHAR(100) NOT NULL DEFAULT '',status VARCHAR(16) NOT NULL DEFAULT '启用',created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS user_profiles(name VARCHAR(191) PRIMARY KEY,display_name VARCHAR(100) NOT NULL,email VARCHAR(191) NOT NULL DEFAULT '',phone VARCHAR(32) NOT NULL DEFAULT '',department_id VARCHAR(64) NULL,status VARCHAR(16) NOT NULL DEFAULT '启用',created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS auth_sessions(
  token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  user_name VARCHAR(191) NOT NULL,
  credential_stamp CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  created_at BIGINT NOT NULL,
  expires_at BIGINT NOT NULL,
  INDEX auth_sessions_user(user_name),
  INDEX auth_sessions_expiry(expires_at)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS payment_methods(id VARCHAR(64) PRIMARY KEY,name VARCHAR(50) NOT NULL UNIQUE,status VARCHAR(16) NOT NULL DEFAULT '启用',sort_order INT NOT NULL DEFAULT 0) ENGINE=InnoDB;
INSERT IGNORE INTO payment_methods(id,name,status,sort_order) SELECT 'bank','银行转账','启用',1 WHERE NOT EXISTS (SELECT 1 FROM payment_methods WHERE id='bank');
INSERT IGNORE INTO payment_methods(id,name,status,sort_order) SELECT 'alipay','支付宝','启用',2 WHERE NOT EXISTS (SELECT 1 FROM payment_methods WHERE id='alipay');
INSERT IGNORE INTO payment_methods(id,name,status,sort_order) SELECT 'wechat','微信','启用',3 WHERE NOT EXISTS (SELECT 1 FROM payment_methods WHERE id='wechat');
INSERT IGNORE INTO payment_methods(id,name,status,sort_order) SELECT 'cash','现金','启用',4 WHERE NOT EXISTS (SELECT 1 FROM payment_methods WHERE id='cash');

CREATE TABLE IF NOT EXISTS feishu_identities(app_id VARCHAR(100) NOT NULL,open_id VARCHAR(191) NOT NULL,user_name VARCHAR(191) NOT NULL,feishu_user_id VARCHAR(191) NOT NULL DEFAULT '',PRIMARY KEY(app_id,open_id),UNIQUE KEY unique_user_app(app_id,user_name)) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS assets(id CHAR(64) PRIMARY KEY,content_type VARCHAR(32) NOT NULL,content MEDIUMBLOB NOT NULL,created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS jst_catalog_jobs(environment VARCHAR(16) PRIMARY KEY,payload LONGTEXT NOT NULL,updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS audit_archives(id VARCHAR(64) PRIMARY KEY,quarter VARCHAR(7) NOT NULL,record_count INT NOT NULL,raw_bytes INT NOT NULL,compressed_bytes INT NOT NULL,sha256 CHAR(64) NOT NULL,content LONGBLOB NOT NULL,created_at VARCHAR(32) NOT NULL,INDEX audit_archive_quarter(quarter)) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS dashboard_targets(month_key CHAR(7) PRIMARY KEY,amount DECIMAL(14,2) NULL,revision BIGINT NOT NULL DEFAULT 0,updated_at VARCHAR(32) NULL,updated_by VARCHAR(191) NULL) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS sales_targets(month_key CHAR(7) NOT NULL,owner VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,amount DECIMAL(14,2) NULL,revision BIGINT NOT NULL DEFAULT 0,updated_at VARCHAR(32) NULL,updated_by VARCHAR(191) NULL,PRIMARY KEY(month_key,owner)) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS sales_target_scope(id TINYINT PRIMARY KEY,mode VARCHAR(16) NOT NULL,department_ids JSON NOT NULL,revision BIGINT NOT NULL DEFAULT 0,updated_at VARCHAR(32) NULL,updated_by VARCHAR(191) NULL,CHECK(id=1),CHECK(mode IN ('all','selected'))) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS feishu_order_approvals(
  order_id VARCHAR(191) PRIMARY KEY,
  status VARCHAR(16) NOT NULL,
  instance_code VARCHAR(191) NULL,
  payload LONGTEXT NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY feishu_approval_poll(status,updated_at),
  UNIQUE KEY feishu_approval_instance(instance_code)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS feishu_order_notes_approvals(
  seq BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  id VARCHAR(64) NOT NULL UNIQUE,
  order_id VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  actor_name VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  status VARCHAR(16) NOT NULL,
  instance_code VARCHAR(191) NULL UNIQUE,
  payload LONGTEXT NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY notes_request(actor_name,request_id),
  KEY notes_order(order_id,seq),
  KEY notes_poll(status,updated_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS feishu_receipt_approvals(
  id VARCHAR(64) PRIMARY KEY,
  status VARCHAR(16) NOT NULL,
  instance_code VARCHAR(191) NULL,
  payload LONGTEXT NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY feishu_receipt_poll(status,updated_at),
  UNIQUE KEY feishu_receipt_instance(instance_code)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS overseas_tax_transfers(
  order_id VARCHAR(191) PRIMARY KEY,
  status VARCHAR(32) NOT NULL,
  payload LONGTEXT NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY overseas_tax_transfer_poll(status,updated_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS overseas_tax_polls(
  order_id VARCHAR(191) PRIMARY KEY,
  claim_id VARCHAR(36) NULL,
  next_attempt_at BIGINT NOT NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS legacy_history_batches(
  source_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  input_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload LONGTEXT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS legacy_history_records(
  id VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  base_token VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  table_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  record_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  table_name VARCHAR(200) NOT NULL,
  payload LONGTEXT NOT NULL,
  UNIQUE KEY legacy_history_source(base_token,table_id,record_id),
  INDEX legacy_history_table(base_token,table_id)
) ENGINE=InnoDB;
-- Closed-month goal cards select one archived table in record order.
SET @legacy_history_has_target_lookup = EXISTS(
  SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
    AND table_name='legacy_history_records' AND index_name='legacy_history_target_lookup'
);
SET @legacy_history_target_lookup_migration = IF(@legacy_history_has_target_lookup, 'DO 0',
  'ALTER TABLE legacy_history_records ADD INDEX legacy_history_target_lookup(table_name,record_id)'
);
PREPARE legacy_history_target_lookup_stmt FROM @legacy_history_target_lookup_migration;
EXECUTE legacy_history_target_lookup_stmt;
DEALLOCATE PREPARE legacy_history_target_lookup_stmt;
-- Original prepayment details are read-only evidence. Keep the image bytes
-- outside /api/assets so an image can only be served through its own order.
CREATE TABLE IF NOT EXISTS legacy_prepayment_sources(
  record_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  order_number VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL UNIQUE,
  payload LONGTEXT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS legacy_prepayment_files(
  record_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  line_no INT NOT NULL,
  content MEDIUMBLOB NOT NULL,
  PRIMARY KEY(record_id,line_no),
  FOREIGN KEY(record_id) REFERENCES legacy_prepayment_sources(record_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS legacy_history_receipts(
  id VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  base_token VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  table_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  record_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload LONGTEXT NOT NULL,
  UNIQUE KEY legacy_history_receipt_source(base_token,table_id,record_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS legacy_history_order_policy(
  order_id VARCHAR(191) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  payload LONGTEXT NOT NULL,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS order_revisions(
  id VARCHAR(64) PRIMARY KEY,
  order_id VARCHAR(191) NOT NULL,
  revision_no INT NOT NULL,
  status VARCHAR(16) NOT NULL,
  payload LONGTEXT NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY order_revision_number(order_id,revision_no)
) ENGINE=InnoDB;

-- Department shop assignments are system configuration, independent of business JSON restore.
CREATE TABLE IF NOT EXISTS order_shop_scope (
  id TINYINT PRIMARY KEY, revision BIGINT NOT NULL, payload JSON NOT NULL, CHECK(id=1)
) ENGINE=InnoDB;
INSERT IGNORE INTO order_shop_scope(id,revision,payload)
  VALUES(1,0,JSON_OBJECT('enabled',FALSE,'departments',JSON_ARRAY(),'members',JSON_ARRAY()));
CREATE TABLE IF NOT EXISTS order_shop_assignments (
  environment VARCHAR(16) NOT NULL,order_id VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  shop_id VARCHAR(19) NOT NULL,PRIMARY KEY(environment,order_id)
) ENGINE=InnoDB;

-- Retail is a read-only projection of ERP documents. It never participates in CRM state replacement.
CREATE TABLE IF NOT EXISTS retail_shops (
  environment VARCHAR(16) NOT NULL, shop_id VARCHAR(19) NOT NULL,
  name VARCHAR(191) NOT NULL, site VARCHAR(100) NOT NULL, owner VARCHAR(100) NOT NULL DEFAULT '',
  enabled TINYINT NOT NULL DEFAULT 0, revision BIGINT NOT NULL DEFAULT 1,
  sale_statuses JSON NULL, market_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO',
  sync_payload JSON NULL, next_sync BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY(environment,shop_id), KEY retail_schedule(environment,enabled,next_sync,shop_id)
) ENGINE=InnoDB;
SET @retail_has_sale_statuses = EXISTS(
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='retail_shops' AND column_name='sale_statuses'
);
SET @retail_status_migration = IF(@retail_has_sale_statuses, 'DO 0',
  'ALTER TABLE retail_shops ADD COLUMN sale_statuses JSON NULL'
);
PREPARE retail_status_migration_stmt FROM @retail_status_migration;
EXECUTE retail_status_migration_stmt;
DEALLOCATE PREPARE retail_status_migration_stmt;
SET @retail_has_market_mode = EXISTS(
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='retail_shops' AND column_name='market_mode'
);
SET @retail_market_migration = IF(@retail_has_market_mode, 'DO 0',
  'ALTER TABLE retail_shops ADD COLUMN market_mode VARCHAR(16) NOT NULL DEFAULT ''AUTO'''
);
PREPARE retail_market_migration_stmt FROM @retail_market_migration;
EXECUTE retail_market_migration_stmt;
DEALLOCATE PREPARE retail_market_migration_stmt;
CREATE TABLE IF NOT EXISTS retail_orders (
  environment VARCHAR(16) NOT NULL, shop_id VARCHAR(19) NOT NULL, o_id VARCHAR(19) NOT NULL,
  so_id VARCHAR(191) NOT NULL, order_date DATE NOT NULL, modified_at VARCHAR(19) NOT NULL,
  modified_ts BIGINT NOT NULL, payload JSON NOT NULL,
  ship_date VARCHAR(10) GENERATED ALWAYS AS (LEFT(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.shipDate')),'null'),10)) STORED,
  PRIMARY KEY(environment,shop_id,o_id),
  KEY retail_by_order(environment,shop_id,order_date),
  KEY retail_by_shipment(environment,shop_id,ship_date),
  KEY retail_by_online_id(environment,shop_id,so_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS retail_identity_secret (
  id TINYINT PRIMARY KEY, secret BINARY(32) NOT NULL, CHECK(id=1)
) ENGINE=InnoDB;
INSERT IGNORE INTO retail_identity_secret(id,secret) VALUES(1,RANDOM_BYTES(32));

-- Server-owned proposals and idempotency keys. Never read authority from the browser's order body.
CREATE TABLE IF NOT EXISTS order_edit_confirmations(
  id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  order_id VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  actor_name VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  request_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  fingerprint VARCHAR(72) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  status VARCHAR(16) NOT NULL,payload LONGTEXT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY edit_request(actor_name,request_id),INDEX edit_pending(order_id,status)
) ENGINE=InnoDB;
