-- ============================================================================
-- 2026-12-22 冲印风格滤镜（非破坏性 · 3 个预设）
--
-- 已建库的环境（本机 / 生产 photo_recall）手工执行一次即可；
-- 新库直接跑 schema.sql 就已经带上这两列，不需要再执行本文件。
--
-- 注意：MySQL 8 的 ADD COLUMN 不支持 IF NOT EXISTS（那是 MariaDB 的扩展），
--       所以这里只写裸 ALTER，重复执行会报 1060 Duplicate column name，属预期行为。
--
-- 语义：filter_id / filter_version 两列都 NULL = 原片。
--       存量行天然是原片，不回填；不加索引（滤镜不进任何查询条件）。
--       缩略图字节不改，file_hash / pHash 仍按原色缩略图算，去重口径不变。
-- ============================================================================

ALTER TABLE pr_photo
    ADD COLUMN filter_id      VARCHAR(16)      NULL COMMENT '冲印风格滤镜 id（vintage/cool/silver），NULL=原片' AFTER dup_of,
    ADD COLUMN filter_version TINYINT UNSIGNED NULL COMMENT '滤镜定义版本（1..255）' AFTER filter_id;
