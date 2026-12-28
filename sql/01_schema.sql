-- ============================================================
-- meet-before AI 优化版：去重字段 + 索引（MySQL 5.7，幂等可重复执行）
-- 说明：
--   menu      = 已下载入库的影片（collect.py 写入），去重只查这张表
--   need_view = 采集记录（标题 + 磁力链接），仅作记录/审计，不参与去重
-- ============================================================

-- 1) menu：归一化番号字段 + 普通索引 + ngram 全文索引
SET @s := (SELECT COUNT(*) FROM information_schema.COLUMNS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'menu' AND COLUMN_NAME = 'code_norm');
SET @sql := IF(@s = 0,
  'ALTER TABLE menu ADD COLUMN code_norm VARCHAR(64) NULL COMMENT ''归一化番号(小写紧凑)'', ADD INDEX idx_menu_code_norm (code_norm), ADD FULLTEXT INDEX ft_menu_code_norm (code_norm) WITH PARSER ngram',
  'SELECT ''menu.code_norm 已存在，跳过''');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 2) need_view：归一化番号 + 磁力链接 + 来源页
SET @s := (SELECT COUNT(*) FROM information_schema.COLUMNS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'need_view' AND COLUMN_NAME = 'code_norm');
SET @sql := IF(@s = 0,
  'ALTER TABLE need_view ADD COLUMN code_norm VARCHAR(64) NULL COMMENT ''归一化番号(小写紧凑)'', ADD COLUMN magnet VARCHAR(1024) NULL COMMENT ''磁力链接'', ADD COLUMN source_url VARCHAR(512) NULL COMMENT ''来源详情页'', ADD INDEX idx_need_view_code_norm (code_norm)',
  'SELECT ''need_view.code_norm 已存在，跳过''');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
