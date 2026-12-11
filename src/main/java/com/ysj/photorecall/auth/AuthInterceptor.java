package com.ysj.photorecall.auth;

import com.ysj.photorecall.common.ApiResponse;
import com.ysj.photorecall.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 鉴权拦截器：除白名单外，所有 /api/** 都要带设备令牌。
 *
 * <p>图片接口（{@code /api/photo/**}）允许用 {@code ?t=token} 传令牌 ——
 * 因为 {@code <image src>} 发不了自定义请求头，这是唯一不牺牲鉴权的做法。</p>
 */
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    public static final String ATTR_USER_ID = "pr_user_id";

    private final TokenService tokenService;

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
            token = request.getParameter("t");
        }

        Long userId = tokenService.verify(token);
        if (userId == null) {
            writeUnauthorized(response);
            return false;
        }
        request.setAttribute(ATTR_USER_ID, userId);
        return true;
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
