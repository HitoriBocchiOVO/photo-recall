-- ============================================================================
-- 2026-12-22 滤镜强度（0..100 滑块 · 持久化）
--
-- 已建库的环境（本机 / 生产 photo_recall）手工执行一次即可；
-- 新库直接跑 schema.sql 就已经带上这一列，不需要再执行本文件。
--
-- 注意：MySQL 8 的 ADD COLUMN 不支持 IF NOT EXISTS（那是 MariaDB 的扩展），
--       所以这里只写裸 ALTER，重复执行会报 1060 Duplicate column name，属预期行为。
--
-- 语义：filter_strength 是 filter_id 的「程度」参数，取值 0..100：
--       100 = 该 (filter_id, filter_version) 的满分配方，0 = 视觉等于原片（但仍保留所选滤镜）。
--       NULL = 未设置，读出来按 100（存量行天然是 NULL，不回填）；
--       filter_id 为 NULL（原片）时该列无意义，写入路径会连同 filter_version 一起写 NULL。
--       不加索引（强度不进任何查询条件）；缩略图字节不改，去重口径不变。
-- ============================================================================

ALTER TABLE pr_photo
    ADD COLUMN filter_strength TINYINT UNSIGNED NULL COMMENT '滤镜强度 0..100，NULL=100（存量/默认满强度）' AFTER filter_version;
