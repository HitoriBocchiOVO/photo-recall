package com.ysj.photorecall.service;

import com.ysj.photorecall.auth.TokenRevokeService;
import com.ysj.photorecall.auth.TokenService;
import com.ysj.photorecall.common.BizException;
import com.ysj.photorecall.config.ObjectStorageService;
import com.ysj.photorecall.dao.UserDao;
import com.ysj.photorecall.dto.UserDtos;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 用户账号体系（SPEC 2026-12-23）：注册 / 登录 / 登出 / 改密码 / 绑手机号 / 完善资料 / 头像。
 *
 * <p><b>身份模型</b>：一行 {@code pr_user} = 一个用户。注册是把当前匿名行<b>就地升级</b>
 * （补 username/password_hash，同一个 id），所以照片零迁移；账号是<b>可选</b>的，
 * 匿名用户的所有既有接口一行都没变。</p>
 *
 * <p><b>三条口径（别自己发挥，验收按这个来）</b>：
 * <ol>
 *   <li><b>错误一律 4001</b> + 契约里写死的中文文案（{@code BizException.param(文案)}），
 *       不新增错误码。登录失败「账号或密码不正确」<b>不区分</b>账号不存在 / 没设密码 / 密码错，防枚举；</li>
 *   <li><b>明文密码只活在这个方法栈里</b>：不落库、不进日志、不进行任何响应对象
 *       （{@code UserRow.passwordHash()} 只在 {@link #login} / {@link #changePassword} 内部比较）；</li>
 *   <li><b>Redis 只用于两件事</b>：登录失败限频（本类）与令牌吊销（{@link TokenRevokeService}）。
 *       两处都是 <b>fail-open</b>：Redis 挂了只 {@code log.warn}，不拦用户。
 *       改密码的失效靠 DB 的 {@code token_epoch}，与 Redis 无关。</li>
 * </ol>
 *
 * <p>BCrypt 直接用 {@code spring-security-crypto} 的 {@link BCryptPasswordEncoder}（强度 10，默认）；
 * 项目<b>没有</b>引 spring-boot-starter-security —— 只借这个哈希工具，鉴权仍由 AuthInterceptor 一条路做。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountService {

    /* ---------------- 校验口径（SPEC §0.2 / §0.5 / §0.7 / §0.8 / §0.9） ---------------- */

    /** 用户名：3–20 位字母、数字或下划线。存储保留用户输入原样（大小写不转换）。 */
    private static final Pattern USERNAME_RE = Pattern.compile("^[A-Za-z0-9_]{3,20}$");

    /** 手机号：11 位大陆手机号。 */
    private static final Pattern PHONE_RE = Pattern.compile("^1[3-9]\\d{9}$");

    private static final int PASSWORD_MIN = 8;
    private static final int PASSWORD_MAX = 32;

    /** 昵称 trim 后 1–20 字。 */
    private static final int NICKNAME_MAX = 20;

    /** 头像字节上限 1MB（前端会先压成 256×256 q80，正常只有几十 KB）。 */
    private static final int AVATAR_MAX_BYTES = 1024 * 1024;

    /** 头像对象存储 key 前缀：{@code avatar/{userId}/{md5}.jpg}。 */
    private static final String AVATAR_KEY_PREFIX = "avatar/";

    /** 登录失败限频：key {@code recall:login:fail:{account 小写}}，窗口 5 分钟，上限 5 次。 */
    private static final String LOGIN_FAIL_KEY_PREFIX = "recall:login:fail:";
    private static final long LOGIN_FAIL_TTL_SECONDS = 300L;
    private static final int LOGIN_FAIL_LIMIT = 5;

    /**
     * 登录 account 的长度上限（CR M-1）：{@code /api/auth/login} 是白名单接口、公网可达，
     * 不设上限就会有人拿超长 account 往共享 Redis 里灌大 key。超限一律按「账号或密码不正确」处理
     * （文案不变，不提供新的枚举信号）；拼限频 key 前再兜一层截断，保证 key 长度有硬上限。
     */
    private static final int LOGIN_ACCOUNT_MAX = 64;

    /* ---------------- 文案（契约写死，一字不改） ---------------- */

    private static final String MSG_USERNAME_RULE = "用户名需为 3–20 位字母、数字或下划线";
    private static final String MSG_PASSWORD_RULE = "密码需 8–32 位且同时包含字母和数字";
    private static final String MSG_NICKNAME_EMPTY = "昵称不能为空";
    private static final String MSG_NICKNAME_MAX = "昵称最多 20 个字";
    private static final String MSG_USERNAME_TAKEN = "用户名已被占用";
    private static final String MSG_ALREADY_REGISTERED = "已登录账号，请先退出后再注册";
    private static final String MSG_LOGIN_EMPTY = "账号和密码不能为空";
    private static final String MSG_LOGIN_FAILED = "账号或密码不正确";
    private static final String MSG_LOGIN_LIMIT = "尝试次数过多，请 5 分钟后再试";
    private static final String MSG_NEED_REGISTER = "请先注册账号";
    private static final String MSG_OLD_PASSWORD_WRONG = "原密码不正确";
    private static final String MSG_NEW_PASSWORD_SAME = "新密码不能与原密码相同";
    private static final String MSG_PHONE_RULE = "手机号格式不正确";
    private static final String MSG_PHONE_TAKEN = "该手机号已被其他账号绑定";
    private static final String MSG_AVATAR_EMPTY = "请选择头像文件";
    private static final String MSG_AVATAR_TOO_BIG = "头像不能超过 1MB";
    private static final String MSG_AVATAR_TYPE = "头像格式不支持，请使用 JPEG 或 PNG";

    /** 用户行没了（拦截器已查过 token_epoch，正常走不到这里）：仍给 4001 而不是 5000。 */
    private static final String MSG_USER_MISSING = "用户不存在";

    /** 头像路径：{@code /api/user/avatar?v={md5前8位}}（前端自己拼 BASE_URL 与 &t=token）。 */
    private static final String AVATAR_URL_PREFIX = "/api/user/avatar?v=";

    /** 版本号长度（md5 前 8 位）。 */
    private static final int AVATAR_VERSION_LEN = 8;

    /**
     * BCrypt 编码器（强度 10 = 默认）。无状态、线程安全，直接做常量，不必做成 Bean
     * ——它没有配置项、也没有第二个实现要替换。
     */
    private static final BCryptPasswordEncoder PASSWORD_ENCODER = new BCryptPasswordEncoder();

    private final UserDao userDao;
    private final TokenService tokenService;
    private final TokenRevokeService tokenRevokeService;
    private final ObjectStorageService storage;
    private final StringRedisTemplate stringRedisTemplate;

    /* ======================= 注册 ======================= */

    /**
     * 注册（就地升级当前匿名用户）：补 username + password_hash（+ 可选昵称）。
     *
     * <p>幂等/并发：用户名唯一靠库的 {@code uk_pr_user_username} 兜底 —— 先 {@code findByUsername}
     * 预查（比较时忽略大小写，靠库默认大小写不敏感排序规则）+ 捕获 {@link DuplicateKeyException}
     * 转同一文案「用户名已被占用」。注册成功即返回新令牌（新令牌指向同一个 userId，epoch 不变）。</p>
     */
    public UserDtos.AuthResp register(long userId, String username, String password, String nickname) {
        UserDao.UserRow row = requireUser(userId);
        if (row.username() != null) {
            // 已经是账号用户：不允许再注册一次（改用户名不在本期范围）
            throw BizException.param(MSG_ALREADY_REGISTERED);
        }
        if (username == null || !USERNAME_RE.matcher(username).matches()) {
            throw BizException.param(MSG_USERNAME_RULE);
        }
        if (!validPassword(password)) {
            throw BizException.param(MSG_PASSWORD_RULE);
        }
        // 昵称选填：空/不传 = 不动原值；给了就必须 1–20 字
        String nick = trimToNull(nickname);
        if (nick != null && nick.length() > NICKNAME_MAX) {
            throw BizException.param(MSG_NICKNAME_MAX);
        }
        // 预查重名（库排序规则让 "=" 大小写不敏感，与唯一索引同口径）
        Optional<UserDao.UserRow> occupied = userDao.findByUsername(username);
        if (occupied.isPresent() && occupied.get().id() != userId) {
            throw BizException.param(MSG_USERNAME_TAKEN);
        }
        String hash = PASSWORD_ENCODER.encode(password);
        try {
            userDao.updateAccount(userId, username, hash);
            if (nick != null) {
                userDao.updateNickname(userId, nick);
            }
        } catch (DuplicateKeyException e) {
            // 并发注册同名：唯一索引兜底，转成同一句文案
            throw BizException.param(MSG_USERNAME_TAKEN);
        }
        UserDao.UserRow updated = requireUser(userId);
        log.info("[账号] 注册成功 userId={} username={}", userId, username);
        return new UserDtos.AuthResp(userId, tokenService.issue(userId, updated.tokenEpoch()), toView(updated));
    }

    /* ======================= 登录 ======================= */

    /**
     * 登录（白名单接口，不需要令牌）：{@code account} 先按 username 查，未命中再按 phone 查。
     *
     * <p><b>限频</b>：key {@code recall:login:fail:{account}}，account 段 = 去首尾空白后<b>转小写</b>
     * （{@code Locale.ROOT}，CR m-1：库的 username 匹配大小写不敏感，key 若原样拼，
     * {@code acct_01} / {@code Acct_01} 各自计数等于把暴力破解上限放宽 2^N 倍），
     * 并截断到 {@value #LOGIN_ACCOUNT_MAX} 字符。每次失败 INCR、首次（=1）EXPIRE 300、
     * INCR 后 TTL 异常（&lt;0）再补一次 EXPIRE 300（CR m-2，避免出现永不过期的锁号 key）；
     * 计数 >= 5 时<b>即使密码正确也拒</b>（否则限频能被"偶尔试一次对的"绕过）。登录成功 DEL 计数。
     * Redis 异常 fail-open。</p>
     *
     * <p><b>account 长度上限（CR M-1）</b>：trim 后长度 > {@value #LOGIN_ACCOUNT_MAX} 直接按登录失败处理
     * （4001「账号或密码不正确」，文案不变，不提供新的枚举信号）——
     * 否则公网可达的本接口能把超长 account 写进共享 Redis 的 key 里。</p>
     *
     * <p>失败文案统一「账号或密码不正确」：账号不存在 / 该账号没设密码 / 密码错三者不区分，防枚举。</p>
     */
    public UserDtos.AuthResp login(String account, String password) {
        String acc = account == null ? "" : account.trim();
        if (acc.isEmpty() || password == null || password.isEmpty()) {
            throw BizException.param(MSG_LOGIN_EMPTY);
        }
        if (acc.length() > LOGIN_ACCOUNT_MAX) {
            // 超长一律当登录失败：与"账号不存在"同一个文案，不给攻击者任何新信号
            log.info("[账号] 登录失败（account 超过长度上限）");
            throw BizException.param(MSG_LOGIN_FAILED);
        }
        String failKey = LOGIN_FAIL_KEY_PREFIX + loginFailAccount(acc);
        if (loginFailCount(failKey) >= LOGIN_FAIL_LIMIT) {
            log.warn("[账号] 登录被限频拒绝");
            throw BizException.param(MSG_LOGIN_LIMIT);
        }
        UserDao.UserRow row = userDao.findByUsername(acc)
                .or(() -> userDao.findByPhone(acc))
                .orElse(null);
        if (row == null || row.passwordHash() == null
                || !PASSWORD_ENCODER.matches(password, row.passwordHash())) {
            // 失败计数 +1（首次带 5 分钟过期）；不分辨具体原因，日志也不记账号
            recordLoginFail(failKey);
            log.info("[账号] 登录失败（账号不存在 / 未设密码 / 密码不正确之一）");
            throw BizException.param(MSG_LOGIN_FAILED);
        }
        // 成功清计数：连着 3 次错 + 1 次对 → 下一次错误的计数从 1 重新开始
        clearLoginFail(failKey);
        log.info("[账号] 登录成功 userId={}", row.id());
        return new UserDtos.AuthResp(row.id(), tokenService.issue(row.id(), row.tokenEpoch()), toView(row));
    }

    /* ======================= 登出 ======================= */

    /**
     * 登出：吊销当前令牌（Redis，TTL = 到 exp）+ 解绑设备（账号用户的 {@code device_id} 置 NULL）。
     *
     * <p>为什么必须解绑：前端清掉 token 后会调 {@code device/register} 建新匿名会话，
     * 若 {@code device_id} 还挂在账号行上，那个接口会把账号行查回来、又签一个账号令牌
     * —— 退出登录等于无效（SPEC §0 第 5 条）。</p>
     *
     * <p>旧式令牌（jti=null）没法吊销（没有 key 可写），只能靠自然过期或改密码，
     * 这里跳过吊销但仍返回成功。</p>
     */
    public void logout(long userId, TokenService.TokenInfo info) {
        if (info != null && info.jti() != null) {
            long remaining = info.exp() - Instant.now().getEpochSecond();
            tokenRevokeService.revoke(info.jti(), remaining);
        }
        userDao.findById(userId)
                .filter(row -> row.username() != null)
                .ifPresent(row -> {
                    userDao.detachDevice(userId);
                    log.info("[账号] 登出并解绑设备 userId={}", userId);
                });
    }

    /* ======================= 修改密码 ======================= */

    /**
     * 改密码：校验原密码 → 换 hash <b>且</b> {@code token_epoch + 1}（一条 SQL）→ 用新 epoch 签新令牌。
     *
     * <p>epoch +1 的效果：该用户此前签发的<b>所有</b>令牌（含其它设备）下一次请求就被拦截器判 4010；
     * 当前设备拿返回的新令牌继续用（前端替换本地 token）。</p>
     */
    public UserDtos.PasswordResp changePassword(long userId, String oldPassword, String newPassword) {
        UserDao.UserRow row = requireUser(userId);
        if (row.username() == null) {
            throw BizException.param(MSG_NEED_REGISTER);
        }
        if (!validPassword(newPassword)) {
            throw BizException.param(MSG_PASSWORD_RULE);
        }
        if (oldPassword == null || row.passwordHash() == null
                || !PASSWORD_ENCODER.matches(oldPassword, row.passwordHash())) {
            throw BizException.param(MSG_OLD_PASSWORD_WRONG);
        }
        if (newPassword.equals(oldPassword)) {
            throw BizException.param(MSG_NEW_PASSWORD_SAME);
        }
        userDao.updatePassword(userId, PASSWORD_ENCODER.encode(newPassword));
        Integer newEpoch = userDao.findTokenEpoch(userId);
        if (newEpoch == null) {
            throw BizException.param(MSG_USER_MISSING);
        }
        log.info("[账号] 修改密码 userId={} 新 epoch={}（此前签发的所有令牌已失效）", userId, newEpoch);
        return new UserDtos.PasswordResp(tokenService.issue(userId, newEpoch));
    }

    /* ======================= 资料 / 绑定手机号 / 头像 ======================= */

    /** 当前用户信息（匿名用户也返回：{@code registered=false}，其余字段省略）。 */
    public UserDtos.UserView me(long userId) {
        return toView(requireUser(userId));
    }

    /** 改昵称：trim 后 1–20 字，立即生效，只 SET nickname 一列（不动其它字段）。 */
    public UserDtos.UserView updateProfile(long userId, String nickname) {
        requireUser(userId);
        String nick = trimToNull(nickname);
        if (nick == null) {
            throw BizException.param(MSG_NICKNAME_EMPTY);
        }
        if (nick.length() > NICKNAME_MAX) {
            throw BizException.param(MSG_NICKNAME_MAX);
        }
        userDao.updateNickname(userId, nick);
        return toView(requireUser(userId));
    }

    /**
     * 绑定手机号（需已注册）：格式 + 唯一性校验；重复绑同号幂等成功，换绑直接覆盖（本期无验证码）。
     *
     * <p>{@code phone_verified} 恒置 0（短信验证二期）；唯一索引兜底并发（DuplicateKeyException
     * 转同一文案「该手机号已被其他账号绑定」）。</p>
     */
    public UserDtos.UserView bindPhone(long userId, String phone) {
        UserDao.UserRow row = requireUser(userId);
        if (row.username() == null) {
            throw BizException.param(MSG_NEED_REGISTER);
        }
        String number = phone == null ? "" : phone.trim();
        if (!PHONE_RE.matcher(number).matches()) {
            throw BizException.param(MSG_PHONE_RULE);
        }
        Optional<UserDao.UserRow> owner = userDao.findByPhone(number);
        if (owner.isPresent() && owner.get().id() != userId) {
            throw BizException.param(MSG_PHONE_TAKEN);
        }
        try {
            userDao.updatePhone(userId, number);
        } catch (DuplicateKeyException e) {
            throw BizException.param(MSG_PHONE_TAKEN);
        }
        log.info("[账号] 绑定手机号 userId={}", userId);
        return toView(requireUser(userId));
    }

    /**
     * 保存头像：校验字节数 → 校验魔数（JPEG/PNG）→ md5 当版本号 → 写对象存储 →
     * 记 {@code avatar_key} → 删旧文件。
     *
     * <p>key = {@code avatar/{userId}/{md5(bytes)}.jpg}：同一张图重传落到同一个 key（幂等、不重复占盘），
     * 换一张图 key 变 → 返回的 {@code avatarUrl?v=md5前8位} 也变，前端缓存自动击穿。
     * 旧 key 与新 key 不同才删（同图重传不能把自己删了）。</p>
     *
     * <p><b>写入顺序（CR m-5）</b>：{@code put(new)} → {@code updateAvatarKey(new)} → {@code delete(old)}。
     * 旧顺序（先删旧文件再写库）在 DB 抖动时会变成「旧文件已删、库里还指着旧 key」→ 头像 404 且救不回来；
     * 现在中间失败最多多留一个孤儿文件（本轮不做清理），不会丢头像。</p>
     */
    public String saveAvatar(long userId, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw BizException.param(MSG_AVATAR_EMPTY);
        }
        if (bytes.length > AVATAR_MAX_BYTES) {
            throw BizException.param(MSG_AVATAR_TOO_BIG);
        }
        if (!looksLikeImage(bytes)) {
            // 只认 JPEG / PNG 魔数（CR m-6）：不校验的话文本、HTML、可执行文件的前 1MB 都能被当头像存下来
            throw BizException.param(MSG_AVATAR_TYPE);
        }
        String md5 = md5Hex(bytes);
        String key = AVATAR_KEY_PREFIX + userId + "/" + md5 + ".jpg";
        UserDao.UserRow row = requireUser(userId);
        String oldKey = row.avatarKey();
        // 先写新对象、再改库、最后删旧对象：任何一步失败都不会留下"头像没了"的空窗
        storage.put(key, bytes);
        userDao.updateAvatarKey(userId, key);
        if (oldKey != null && !oldKey.equals(key)) {
            storage.delete(oldKey);
        }
        log.info("[账号] 更新头像 userId={} key={} bytes={}", userId, key, bytes.length);
        return avatarUrl(key);
    }

    /**
     * 取头像字节。
     *
     * @return 字节；无头像（{@code avatar_key} 为 NULL 或对象已不在）返回 null，Controller 转 HTTP 404
     */
    public byte[] avatar(long userId) {
        UserDao.UserRow row = requireUser(userId);
        if (row.avatarKey() == null) {
            return null;
        }
        return storage.get(row.avatarKey());
    }

    /* ======================= 视图转换 ======================= */

    /**
     * 用户行 → {@code UserView}（null 字段在 non_null 下自动省略）。
     *
     * <p>{@code phoneVerified} 的省略口径：<b>只有绑了手机才给</b>（未绑定 → null → 省略）；
     * 绑了就恒 {@code false}（本期没有短信验证，库里 phone_verified 恒 0）。</p>
     */
    private UserDtos.UserView toView(UserDao.UserRow row) {
        return new UserDtos.UserView(
                row.id(),
                row.username() != null,
                row.username(),
                row.nickname(),
                row.phone(),
                row.phone() != null ? Boolean.valueOf(row.phoneVerified() == 1) : null,
                avatarUrl(row.avatarKey()));
    }

    /* ======================= 内部工具 ======================= */

    /** 取用户行；没了就 4001（拦截器已经查过 token_epoch，正常情况走不到）。 */
    private UserDao.UserRow requireUser(long userId) {
        return userDao.findById(userId).orElseThrow(() -> BizException.param(MSG_USER_MISSING));
    }

    /** trim 后为空返回 null（"空/不传 = 不动原值" 的语义靠它判定）。 */
    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /**
     * 密码规则：8–32 位，至少一个字母 + 至少一个数字，不允许空白字符。
     *
     * <p>「字母/数字」按 ASCII 判（{@code Character.isLetter} 会把中文算成字母，这里不认）；
     * 其它可见字符（{@code !@#$} 等）允许，只是不能单独构成密码。</p>
     */
    static boolean validPassword(String pwd) {
        if (pwd == null || pwd.length() < PASSWORD_MIN || pwd.length() > PASSWORD_MAX) {
            return false;
        }
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < pwd.length(); i++) {
            char c = pwd.charAt(i);
            if (Character.isWhitespace(c)) {
                return false;
            }
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                hasLetter = true;
            } else if (c >= '0' && c <= '9') {
                hasDigit = true;
            }
        }
        return hasLetter && hasDigit;
    }

    /** 头像路径：v 取 key 末段 {@code {md5}.jpg} 的 md5 前 8 位。 */
    private static String avatarUrl(String avatarKey) {
        if (avatarKey == null || avatarKey.isBlank()) {
            return null;
        }
        int slash = avatarKey.lastIndexOf('/');
        String file = slash >= 0 ? avatarKey.substring(slash + 1) : avatarKey;
        if (file.endsWith(".jpg")) {
            file = file.substring(0, file.length() - ".jpg".length());
        }
        String version = file.length() > AVATAR_VERSION_LEN ? file.substring(0, AVATAR_VERSION_LEN) : file;
        return AVATAR_URL_PREFIX + version;
    }

    /**
     * 头像魔数校验（CR m-6）：只认 JPEG（{@code FF D8 FF}）与 PNG（{@code 89 50 4E 47}）。
     *
     * <p>为什么值得做：服务端固定按 {@code image/jpeg} 回字节，不做校验等于「用户可控的任意字节被当图片存/发」；
     * 前端会先转码成 JPEG，只有绕过前端的直连客户端能触发。字节按无符号比较（Java 的 byte 是有符号的）。</p>
     */
    private static boolean looksLikeImage(byte[] bytes) {
        boolean jpeg = bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF;
        if (jpeg) {
            return true;
        }
        return bytes.length >= 4
                && (bytes[0] & 0xFF) == 0x89 && (bytes[1] & 0xFF) == 0x50
                && (bytes[2] & 0xFF) == 0x4E && (bytes[3] & 0xFF) == 0x47;
    }

    /** 32 位小写 hex 的 md5（{@code HexFormat} 输出就是小写）。 */
    private static String md5Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("MD5 不可用", e);
        }
    }

    /* ---------------- 登录失败限频（Redis，fail-open） ---------------- */

    /**
     * 限频 key 里的 account 片段（CR m-1 / M-1）：转小写（{@code Locale.ROOT}，避免土耳其语 i 之类的
     * 区域化差异）+ 截断到 {@value #LOGIN_ACCOUNT_MAX} 字符 —— 调用方已经拦过超长输入，
     * 这里再兜一层，保证无论谁调用都不会拼出超长 key。
     *
     * <p>只影响限频计数归属，<b>不影响查库</b>：username 命中仍按用户输入原样查（库排序规则本来大小写不敏感）。</p>
     */
    private static String loginFailAccount(String acc) {
        String lower = acc.toLowerCase(Locale.ROOT);
        return lower.length() > LOGIN_ACCOUNT_MAX ? lower.substring(0, LOGIN_ACCOUNT_MAX) : lower;
    }

    /** 读失败计数；Redis 异常 → 0（不拦人）+ log.warn。 */
    private int loginFailCount(String failKey) {
        try {
            String raw = stringRedisTemplate.opsForValue().get(failKey);
            if (raw == null) {
                return 0;
            }
            return Integer.parseInt(raw.trim());
        } catch (Exception e) {
            log.warn("[账号] 登录限频计数读取失败（fail-open，不拦）", e);
            return 0;
        }
    }

    /**
     * 失败计数 +1，并保证这个 key 一定有 5 分钟过期（CR m-2）。
     *
     * <p>为什么不能只在 {@code count == 1} 时 EXPIRE：INCR 与 EXPIRE 是两条独立命令，
     * 若进程正好在两条之间挂掉/断连，key 会留下来但 TTL 为 -1 → 计数涨到 5 之后<b>永久</b>返回
     * 「尝试次数过多」，只能人工 DEL。这里在 INCR 之后补一次 TTL 检查（{@code <0} = 没有过期时间），
     * 有就补设 300 秒，把「永久锁号」堵死。</p>
     */
    private void recordLoginFail(String failKey) {
        try {
            Long count = stringRedisTemplate.opsForValue().increment(failKey);
            if (count != null && count == 1L) {
                stringRedisTemplate.expire(failKey, Duration.ofSeconds(LOGIN_FAIL_TTL_SECONDS));
            } else {
                Long ttl = stringRedisTemplate.getExpire(failKey);
                if (ttl == null || ttl < 0) {
                    // -1 = key 存在但没设过期（上面那个崩溃窗口）；-2 = 已不存在，补一次也无害
                    stringRedisTemplate.expire(failKey, Duration.ofSeconds(LOGIN_FAIL_TTL_SECONDS));
                }
            }
        } catch (Exception e) {
            log.warn("[账号] 登录限频计数写入失败（fail-open，不拦）", e);
        }
    }

    /** 登录成功清计数。 */
    private void clearLoginFail(String failKey) {
        try {
            stringRedisTemplate.delete(failKey);
        } catch (Exception e) {
            log.warn("[账号] 登录限频计数清除失败", e);
        }
    }
}
