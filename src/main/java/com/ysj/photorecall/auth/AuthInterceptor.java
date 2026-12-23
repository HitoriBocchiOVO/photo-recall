package com.ysj.photorecall.auth;

import com.ysj.photorecall.common.ErrorCode;
import com.ysj.photorecall.dao.UserDao;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 鉴权拦截器：除白名单外，所有 /api/** 都要带令牌。
 *
 * <p>图片接口（{@code /api/photo/**}、{@code /api/user/avatar}）允许用 {@code ?t=token} 传令牌 ——
 * 因为 {@code <image src>} 发不了自定义请求头，这是唯一不牺牲鉴权的做法。
 * 且这个兜底<b>只对 {@code GET} + 这两类路径</b>生效（CR m-4，见 {@link #queryToken}），
 * 其余路径/方法只认 {@code Authorization} 头。</p>
 *
 * <p>校验三步（SPEC 2026-12-23 §0 第 4 条）：
 * <ol>
 *   <li>验签 + 解析（{@link TokenService#verify}）：不合法 / 过期 → 4010；</li>
 *   <li>比对 DB 的 {@code pr_user.token_epoch}：<b>每个请求查一次</b>，用户不存在或 epoch 不等 → 4010。
 *       这就是"改密码后该用户所有旧令牌立刻失效"的实现（包括其它设备）——不查库就只有过期能兜底；</li>
 *   <li>{@code jti} 非空时查 Redis 吊销表：命中 → 4010（登出的令牌）。旧式 2 段令牌 {@code jti=null}，
 *       跳过这一步（它们只能靠改密码 epoch 或自然过期失效）。</li>
 * </ol>
 * 4010 的响应体保持原样 {@code {"code":4010,"msg":"设备令牌无效"}}，前端据此重新 register。</p>
 */
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    /** 令牌解析出的 userId：下游 Controller 用它做用户隔离。 */
    public static final String ATTR_USER_ID = "pr_user_id";

    /** 令牌解析结果 {@link TokenService.TokenInfo}：登出要用 jti 与 exp。 */
    public static final String ATTR_TOKEN = "pr_token";

    private final TokenService tokenService;
    private final UserDao userDao;
    private final TokenRevokeService tokenRevokeService;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        // 预检请求直接放过，否则浏览器 CORS 预检永远拿不到 200
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        String token = request.getHeader("Authorization");
        if (token != null && token.startsWith("Bearer ")) {
            token = token.substring(7);
        }
        if (token == null || token.isBlank()) {
            token = queryToken(request);
        }

        TokenService.TokenInfo info = tokenService.verify(token);
        if (info == null) {
            writeUnauthorized(response);
            return false;
        }

        // 每个请求查一次 token_epoch：改密码 +1 后旧令牌（含其它设备）立即 4010
        Integer epoch = userDao.findTokenEpoch(info.userId());
        if (epoch == null || epoch != info.epoch()) {
            writeUnauthorized(response);
            return false;
        }

        // 登出的令牌在 Redis 吊销表里；旧式令牌 jti 为 null，没有吊销记录
        if (info.jti() != null && tokenRevokeService.isRevoked(info.jti())) {
            writeUnauthorized(response);
            return false;
        }

        request.setAttribute(ATTR_USER_ID, info.userId());
        request.setAttribute(ATTR_TOKEN, info);
        return true;
    }

    /**
     * {@code ?t=} 兜底令牌（CR m-4）：<b>只</b>对「GET + 图片类路径」生效 ——
     * 路径以 {@code /api/photo/} 开头（缩略图/原图）或等于 {@code /api/user/avatar}。
     *
     * <p>为什么收窄：{@code <image src>} 发不了自定义请求头，所以图片接口必须留 query 传令牌；
     * 但 {@code ?t=} 一旦对所有路径/方法都认，令牌就会跑进 nginx access log、代理日志、Referer
     * ——本轮新增的 {@code POST /api/auth/logout|password} 这类写接口尤其不该走 query。
     * 其余路径/方法只认 {@code Authorization} 头（不认就落到 4010）。</p>
     *
     * <p>路径取值注意：{@code request.getRequestURI()} 是「contextPath + servletPath」的<b>编码后</b>形态，
     * 不像 {@code getServletPath()} 那样可能被 servlet 映射改写。当前应用没有配 context-path，
     * 但这里仍先剥掉 contextPath 再判定，避免换部署形态后判断失效。</p>
     *
     * @return query 里的令牌；不是 GET / 不是图片类路径 / 没带 t 参数都返回 null
     */
    private static String queryToken(HttpServletRequest request) {
        if (!"GET".equalsIgnoreCase(request.getMethod())) {
            return null;
        }
        String uri = request.getRequestURI();
        if (uri == null) {
            return null;
        }
        String ctx = request.getContextPath();
        String path = (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx))
                ? uri.substring(ctx.length())
                : uri;
        if (path.startsWith("/api/photo/") || "/api/user/avatar".equals(path)) {
            return request.getParameter("t");
        }
        return null;
    }

    private void writeUnauthorized(HttpServletResponse response) throws Exception {
        response.setStatus(200);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(String.format(
                "{\"code\":%d,\"msg\":\"%s\"}",
                ErrorCode.UNAUTHORIZED.getCode(), ErrorCode.UNAUTHORIZED.getMsg()));
    }
}
