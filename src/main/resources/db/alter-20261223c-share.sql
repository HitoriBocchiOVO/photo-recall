-- ============================================================================
-- 2026-12-23c 分享卡片 + 只读链接（公开分享，SPEC 2026-12-23 §0.2）
--
-- 已建库的环境（本机 / 生产 photo_recall）手工执行一次即可；
-- 新库直接跑 schema.sql 就已经带上这张表，不需要再执行本文件。
--
-- 语义：
--   * 一行 pr_share = 一张照片对外的一条只读链接；share_key 是 16 位 base62
--     （A-Za-z0-9，SecureRandom 生成，uk_pr_share_key 兜底），不可枚举；
--   * 有效分享 = revoked = 0 AND expire_at > NOW()（**读取时判定**，不做定时任务）；
--     过期 / 已撤销 / 不存在 → 公开 meta 接口 4001「这个分享已失效」、公开 thumb 接口 HTTP 404；
--   * 同一张照片同时只保留 1 条有效分享（POST /api/share 命中有效分享就复用同一条、
--     只更新 caption，expire_at 不变）；撤销或过期后再分享 = 新 key；
--   * 撤销是置 revoked = 1（不物理删，保留 view_count）；
--   * 删照片（DELETE /api/photo/{id}）时在同事务里删掉该照片的所有 pr_share 行。
--
-- 不改任何既有表 / 既有口径（时间线、地点、回忆、弹窗、滤镜、账号、家庭共享）。
-- ============================================================================

CREATE TABLE IF NOT EXISTS pr_share (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    share_key   CHAR(16)    NOT NULL COMMENT '分享 key（base62 16 位，不可枚举）',
    photo_id    BIGINT      NOT NULL COMMENT '被分享的照片',
    owner_id    BIGINT      NOT NULL COMMENT '分享创建者 = 照片所有者',
    caption     VARCHAR(64) NULL COMMENT '一句话文案（按码点 ≤20，可空）',
    expire_at   DATETIME    NOT NULL COMMENT '过期时间（创建时 now + 7 天）',
    revoked     TINYINT     NOT NULL DEFAULT 0 COMMENT '1=作者已撤销',
    view_count  INT         NOT NULL DEFAULT 0 COMMENT '只读页打开次数',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_share_key (share_key),
    KEY idx_pr_share_photo (photo_id),
    KEY idx_pr_share_owner (owner_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
