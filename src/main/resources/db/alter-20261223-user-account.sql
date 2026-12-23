-- ============================================================================
-- 2026-12-23 用户账号体系（账号密码注册登录 + 绑定手机号 + 完善资料 + 修改密码 + 登出）
--
-- 已建库的环境（本机 / 生产 photo_recall）手工执行一次即可；
-- 新库直接跑 schema.sql 就已经带上这些列与索引，不需要再执行本文件。
--
-- 注意：MySQL 8 的 ADD COLUMN 不支持 IF NOT EXISTS（那是 MariaDB 的扩展），
--       所以这里只写裸 ALTER，重复执行会报 1060 Duplicate column name
--       / 1061 Duplicate key name，属预期行为。
--
-- 语义：
--   * device_id 从 NOT NULL 改为可 NULL —— 登出时解绑设备（置 NULL），
--     之后同一个 deviceId 再 register 会建新的匿名用户，否则退出登录等于无效；
--   * username = 登录用户名，NULL 表示匿名用户（大小写不敏感唯一，靠库排序规则
--     utf8mb4_general_ci；存储保留用户输入原样）；
--   * password_hash = BCrypt（spring-security-crypto，强度 10）哈希，永不回给客户端；
--   * phone = 绑定手机号（11 位），NULL 表示未绑定；phone_verified 本期恒 0（短信验证码二期）；
--   * avatar_key = 头像对象存储 key（avatar/{userId}/{md5}.jpg），NULL 表示无头像；
--   * token_epoch = 令牌纪元：改密码时 +1，该用户此前签发的所有令牌立即失效（含其它设备）。
--   * 唯一索引 uk_pr_user_username / uk_pr_user_phone 兜底并发写入（MySQL 唯一索引
--     允许多个 NULL，所以匿名行 / 未绑定手机的行互不冲突）；原 uk_pr_user_device 保留。
--   * 不改任何既有表 / 既有口径（去重、时间线、地点、回忆、弹窗、滤镜、删除、导入）。
-- ============================================================================

ALTER TABLE pr_user
    MODIFY COLUMN device_id VARCHAR(64) NULL COMMENT '匿名设备标识；登出后解绑为 NULL',
    ADD COLUMN username VARCHAR(32) NULL COMMENT '登录用户名（3-20 位字母数字下划线），NULL=匿名',
    ADD COLUMN password_hash VARCHAR(100) NULL COMMENT 'BCrypt 哈希',
    ADD COLUMN phone VARCHAR(20) NULL COMMENT '绑定手机号，NULL=未绑定',
    ADD COLUMN phone_verified TINYINT NOT NULL DEFAULT 0 COMMENT '1=已短信验证；本期恒 0',
    ADD COLUMN avatar_key VARCHAR(200) NULL COMMENT '头像对象存储 key',
    ADD COLUMN token_epoch INT NOT NULL DEFAULT 0 COMMENT '令牌纪元：改密码 +1，旧令牌全失效',
    ADD UNIQUE KEY uk_pr_user_username (username),
    ADD UNIQUE KEY uk_pr_user_phone (phone);
