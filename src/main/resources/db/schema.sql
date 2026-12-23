-- ============================================================================
-- photo-recall 表结构（MySQL 8.0，utf8mb4）
-- 设计要点：
--   1. 不存原图，只存缩略图的对象存储 key（thumb_key）
--   2. 分页一律游标（shot_day + id），不用 offset
--   3. 那年今日靠物化表 memory_push，唯一键保证推送幂等
--   4. pHash 拆 4 段 16bit 建桶，避免相似比对 O(n²)
-- ============================================================================

CREATE DATABASE IF NOT EXISTS photo_recall
    DEFAULT CHARACTER SET utf8mb4
    COLLATE utf8mb4_general_ci;

USE photo_recall;

-- 用户 ------------------------------------------------------------------------
-- 身份模型（SPEC 2026-12-23 §0 第 1 条）：一行 pr_user = 一个用户。
--   * 匿名用户只有 device_id；注册是把当前匿名行**就地升级**（补 username/password_hash，
--     同一个 id，照片的 user_id 不变，所以照片零迁移）；
--   * device_id 改为可 NULL：登出时解绑设备（置 NULL），之后同一个 deviceId 再 register
--     会拿到新的匿名 userId，而不是又回到账号行；
--   * 用户名 / 手机号用唯一索引兜底并发（MySQL 唯一索引允许多个 NULL，所以匿名行不冲突）。
CREATE TABLE IF NOT EXISTS pr_user (
    id             BIGINT       AUTO_INCREMENT PRIMARY KEY,
    device_id      VARCHAR(64)  NULL COMMENT '匿名设备标识；登出后解绑为 NULL',
    username       VARCHAR(32)  NULL COMMENT '登录用户名（3-20 位字母数字下划线），NULL=匿名',
    password_hash  VARCHAR(100) NULL COMMENT 'BCrypt 哈希',
    nickname       VARCHAR(50)  NULL,
    phone          VARCHAR(20)  NULL COMMENT '绑定手机号，NULL=未绑定',
    phone_verified TINYINT      NOT NULL DEFAULT 0 COMMENT '1=已短信验证；本期恒 0',
    avatar_key     VARCHAR(200) NULL COMMENT '头像对象存储 key',
    token_epoch    INT          NOT NULL DEFAULT 0 COMMENT '令牌纪元：改密码 +1，旧令牌全失效',
    active_flag    TINYINT      NOT NULL DEFAULT 1 COMMENT '1=活跃，预计算只跑活跃用户',
    last_open      DATETIME     NULL,
    create_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_user_device (device_id),
    UNIQUE KEY uk_pr_user_username (username),
    UNIQUE KEY uk_pr_user_phone (phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 照片（只存元数据 + 缩略图 key）------------------------------------------------
CREATE TABLE IF NOT EXISTS pr_photo (
    id          BIGINT       AUTO_INCREMENT PRIMARY KEY,
    user_id     BIGINT       NOT NULL,
    file_hash   CHAR(32)     NOT NULL COMMENT 'MD5，精确去重',
    phash       CHAR(16)     NOT NULL COMMENT '64bit 感知哈希 hex',
    shot_day    DATE         NOT NULL COMMENT '拍摄日（已按 EXIF 时区归一到本地日）',
    shot_time   DATETIME     NOT NULL COMMENT '拍摄时间（本地时间）',
    tz_offset   SMALLINT     NOT NULL DEFAULT 480 COMMENT 'EXIF 时区偏移，单位分钟',
    width       INT          NOT NULL,
    height      INT          NOT NULL,
    thumb_key   VARCHAR(200) NOT NULL COMMENT '对象存储 key，不存 URL（换域名不改数据）',
    thumb_size  INT          NOT NULL COMMENT '字节数，用于成本统计',
    dev_model   VARCHAR(64)  NULL,
    city        VARCHAR(50)  NULL COMMENT 'GPS 反查城市，精度只到城市',
    deleted     TINYINT      NOT NULL DEFAULT 0 COMMENT '软删标记：1=用户已删除，所有查询必须过滤',
    dup_of      BIGINT       NULL COMMENT '被判为重复时指向保留的那张',
    filter_id      VARCHAR(16)       NULL COMMENT '冲印风格滤镜 id（vintage/cool/silver），NULL=原片；非破坏性，不改缩略图字节',
    filter_version TINYINT UNSIGNED  NULL COMMENT '滤镜定义版本（1..255），与 filter_id 同时为 NULL 或同时非空',
    filter_strength TINYINT UNSIGNED NULL COMMENT '滤镜强度 0..100，NULL=100（存量/默认满强度）',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_photo_hash (user_id, file_hash),
    KEY idx_pr_photo_timeline (user_id, shot_day DESC, id DESC),
    KEY idx_pr_photo_alive (user_id, deleted, shot_day, id),
    KEY idx_pr_photo_phash (user_id, phash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- pHash 分桶（相似去重加速）----------------------------------------------------
-- 64bit 拆 4 段 16bit，每张照片插 4 行；查询时只在同桶内算汉明距离
CREATE TABLE IF NOT EXISTS pr_phash_bucket (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    user_id     BIGINT      NOT NULL,
    part_no     TINYINT     NOT NULL COMMENT '0..3',
    part_value  SMALLINT    NOT NULL COMMENT '该段 16bit 值（有符号存储）',
    photo_id    BIGINT      NOT NULL,
    KEY idx_pr_phash_bucket (user_id, part_no, part_value)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 按天聚合（喂时间线，"某年某月共几张"）----------------------------------------
CREATE TABLE IF NOT EXISTS pr_timeline_day (
    user_id     BIGINT   NOT NULL,
    day         DATE     NOT NULL,
    photo_count INT      NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 那年今日（物化 + 推送幂等）---------------------------------------------------
CREATE TABLE IF NOT EXISTS pr_memory_push (
    id          BIGINT     AUTO_INCREMENT PRIMARY KEY,
    user_id     BIGINT     NOT NULL,
    day         DATE       NOT NULL COMMENT '今天（推送/展示的目标日）',
    photo_ids   TEXT       NOT NULL COMMENT '预计算好的照片 id 列表，逗号分隔，上限 20',
    years       VARCHAR(50) NOT NULL COMMENT '涉及的年份，如 2019,2022',
    pushed_at   DATETIME   NULL COMMENT '推送成功时间，NULL=未推',
    UNIQUE KEY uk_pr_memory_user_day (user_id, day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 上传会话（断点续传）---------------------------------------------------------
CREATE TABLE IF NOT EXISTS pr_upload_session (
    id           BIGINT      AUTO_INCREMENT PRIMARY KEY,
    upload_id    CHAR(32)    NOT NULL COMMENT '客户端生成，幂等键',
    user_id      BIGINT      NOT NULL,
    total_parts  INT         NOT NULL,
    done_parts   INT         NOT NULL DEFAULT 0,
    status       VARCHAR(16) NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN/DONE/ABORTED',
    create_time  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_upload_id (upload_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 家庭共享（SPEC 2026-12-23b）--------------------------------------------------
-- 四张表的关系：
--   pr_family        一个用户同时只能属于 1 个家庭；owner_id 唯一（一个人最多创建一个家庭）；
--   pr_family_member 家庭成员（OWNER = 创建者，VIEWER = 邀请码加入），上限 20 人（含 OWNER）；
--   pr_album         共享相册，挂在家庭下，同家庭内不可重名（一个相册只属于一个家庭）；
--   pr_album_photo   相册 ↔ 照片的关联（「挑出来放进相册」），是跨用户可见性的唯一依据。
--
-- 可见性铁律：一张照片能被看到，当且仅当 ① 我是照片所有者，或
-- ② 我是某家庭成员且该照片被放进了这个家庭的某个共享相册（pr_album_photo 有关联）。
-- 没有第三种。移除关联 / 退出家庭后立即不可见。
--
-- 约束（应用层 + 唯一索引兜底）：
--   * 邀请码 = pr_family.invite_code（8 位、唯一，OWNER 可轮换，旧码立即失效）；
--   * 家庭名不可改（{OWNER 昵称}的家，创建时快照）；
--   * 相册名创建时定且不可改名，同家庭内唯一 → uk_pr_album_family_name。
--
-- 名字口径提醒：本组表**没有** invite_code 列（旧 pr_album_member 的 invite_code 已删），
-- 邀请码只存在 pr_family 上。
CREATE TABLE IF NOT EXISTS pr_family (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    owner_id    BIGINT      NOT NULL COMMENT '创建者 user id',
    name        VARCHAR(50) NOT NULL COMMENT '家庭名（自动 {OWNER 昵称}的家，不可改）',
    invite_code CHAR(8)     NOT NULL COMMENT '当前邀请码，OWNER 可轮换',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_family_owner (owner_id),
    UNIQUE KEY uk_pr_family_invite (invite_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 家庭成员（OWNER 唯一 / VIEWER 为邀请码加入的成员）
-- role 只有两种取值：OWNER / VIEWER（v1 不做相册级角色，见 SPEC §五.3）
CREATE TABLE IF NOT EXISTS pr_family_member (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    family_id   BIGINT      NOT NULL COMMENT '家庭 id',
    user_id     BIGINT      NOT NULL,
    role        VARCHAR(16) NOT NULL DEFAULT 'VIEWER' COMMENT 'OWNER/VIEWER',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_family_member (family_id, user_id),
    KEY idx_pr_family_member_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 共享相册（挂在家庭下；相册对其所在家庭的**全部成员**可见）
CREATE TABLE IF NOT EXISTS pr_album (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    family_id   BIGINT      NOT NULL COMMENT '所属家庭',
    name        VARCHAR(30) NOT NULL COMMENT '共享相册名（1-20 字）',
    created_by  BIGINT      NOT NULL COMMENT '相册创建者 user id',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_album_family_name (family_id, name),
    KEY idx_pr_album_family (family_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 相册里挑进来的照片（只存关联，不复制照片行；删相册 / 移出相册都不删原图）
CREATE TABLE IF NOT EXISTS pr_album_photo (
    id          BIGINT      AUTO_INCREMENT PRIMARY KEY,
    album_id    BIGINT      NOT NULL,
    photo_id    BIGINT      NOT NULL,
    added_by    BIGINT      NOT NULL COMMENT '谁放进来的 user id',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_pr_album_photo (album_id, photo_id),
    KEY idx_pr_album_photo_photo (photo_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ----------------------------------------------------------------------------
-- pr_share：分享卡片 + 只读链接（公开分享，SPEC 2026-12-23 §0.2）
--
-- 一行 = 一张照片对外的一条只读链接；share_key 是 16 位 base62（A-Za-z0-9，
-- SecureRandom 生成，uk_pr_share_key 兜底重试），不可枚举。
-- 有效分享 = revoked = 0 AND expire_at > NOW()（读取时判定，没有定时任务）。
-- 同一张照片同时只保留 1 条有效分享（重复分享复用同一条、只更新 caption）；
-- 撤销 = 置 revoked = 1（不物理删，保留 view_count）。
-- 删照片（DELETE /api/photo/{id}）时在同事务里删掉该照片的所有 pr_share 行。
-- ----------------------------------------------------------------------------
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
