package com.ysj.photorecall.config;

import com.ysj.photorecall.auth.AuthInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 配置：CORS + 鉴权拦截。
 *
 * <p>CORS 只对本地开发端口放开（H5 dev 在 5180），App 端不走 CORS。
 * 上线到服务器时前端与后端同源（nginx 反代），这段可以留着不影响。</p>
 */
@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/health",
                        "/api/device/register",
                        // 登录不要令牌（手上还没有账号的令牌；失败限频在 service 里靠 Redis 做）
                        "/api/auth/login",
                        // 公开只读分享（SPEC 2026-12-23 §一.6）：只放这一个前缀。
                        // 千万不要加 "/api/share/**" —— /api/share/mine、POST /api/share、
                        // DELETE /api/share/{key} 都必须带令牌（那些在 ShareController，
                        // 公开这俩在 PublicShareController，前缀就是分开的）。
                        "/api/pub/share/**"
                );
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns("http://127.0.0.1:*", "http://localhost:*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .maxAge(3600);
    }
}
