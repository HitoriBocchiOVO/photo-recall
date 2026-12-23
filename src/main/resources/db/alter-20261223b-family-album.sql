-- ============================================================================
-- 2026-12-23b 家庭共享相册（家庭组 + 共享相册 + 挑选式共享）
--
-- 已建库的环境（本机 / 生产 photo_recall）手工执行一次即可；
-- 新库直接跑 schema.sql 就已经带上这 4 张表，不需要再执行本文件。
--
-- 语义（SPEC §0.2）：
--   * 旧表 pr_album_member 是**空表**，语义本来就是「成员」，直接改名成 pr_family_member：
--       album_id -> family_id（家庭 id）、去掉 invite_code 列与 idx_pr_album_invite
--       （邀请码挪到 pr_family.invite_code，8 位、唯一）、
--       uk_pr_album_member -> uk_pr_family_member（family_id, user_id）、
--       补一个 idx_pr_family_member_user（user_id）给「我属于哪个家庭」的查询用；
--   * pr_family         ：家庭（一个用户同时只能属于 1 个家庭；一个用户最多创建 1 个家庭）；
--   * pr_album          ：共享相册，挂在家庭下，同家庭内不可重名；
--   * pr_album_photo    ：相册 ↔ 照片的关联（= 「挑出来放进相册」），是跨用户可见性的唯一依据；
--   * 一张照片能被别人看到，当且仅当「我是该照片所有者」或「我是家庭成员且照片在该家庭的某个相册里」；
--   * 不改任何既有表 / 既有口径（去重、时间线、地点、回忆、弹窗、滤镜、账号、删除）。
--
-- 注意：MySQL 8 的 ALTER 不支持 IF NOT EXISTS（那是 MariaDB 的扩展），所以这里只写裸语句，
--       重复执行会报 1050 Table already exists / 1060 Duplicate column / 1061 Duplicate key
--       之类，属预期行为。
-- ============================================================================

RENAME TABLE pr_album_member TO pr_family_member;
ALTER TABLE pr_family_member
    CHANGE COLUMN album_id family_id BIGINT NOT NULL COMMENT '家庭 id',
    DROP INDEX idx_pr_album_invite,
    DROP COLUMN invite_code,
    RENAME INDEX uk_pr_album_member TO uk_pr_family_member,
    ADD KEY idx_pr_family_member_user (user_id),
    MODIFY COLUMN role VARCHAR(16) NOT NULL DEFAULT 'VIEWER' COMMENT 'OWNER/VIEWER';

CREATE TABLE IF NOT EXISTS pr_family (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    owner_id    BIGINT      NOT NULL COMMENT '创建者 user id',
    name        VARCHAR(50) NOT NULL COMMENT '家庭名（自动 {OWNER 昵称}的家，不可改）',
    invite_code CHAR(8)     NOT NULL COMMENT '当前邀请码，OWNER 可轮换',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_family_owner (owner_id),
    UNIQUE KEY uk_pr_family_invite (invite_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pr_album (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    family_id   BIGINT      NOT NULL COMMENT '所属家庭',
    name        VARCHAR(30) NOT NULL COMMENT '共享相册名（1-20 字）',
    created_by  BIGINT      NOT NULL COMMENT '相册创建者 user id',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_album_family_name (family_id, name),
    KEY idx_pr_album_family (family_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS pr_album_photo (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    album_id    BIGINT      NOT NULL,
    photo_id    BIGINT      NOT NULL,
    added_by    BIGINT      NOT NULL COMMENT '谁放进来的 user id',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_album_photo (album_id, photo_id),
    KEY idx_pr_album_photo_photo (photo_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
