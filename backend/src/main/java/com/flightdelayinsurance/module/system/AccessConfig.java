package com.flightdelayinsurance.module.system;

import jakarta.servlet.http.*;
import org.slf4j.*;
import org.springframework.context.annotation.*;
import org.springframework.web.servlet.*;
import org.springframework.web.servlet.config.annotation.*;
import org.springframework.web.servlet.HandlerMapping;

@Configuration
@Profile("business")
public class AccessConfig implements WebMvcConfigurer {
    private static final Logger audit=LoggerFactory.getLogger("business.audit");
    private final SessionService sessions;
    public AccessConfig(SessionService sessions) { this.sessions=sessions; }
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest req,HttpServletResponse res,Object handler) {
                res.setHeader("Cache-Control","no-store");
                if ("POST".equals(req.getMethod()) && "/api/auth/login".equals(req.getServletPath())) return true;
                req.setAttribute("actor",sessions.identify(req.getHeader("Authorization")));
                return true;
            }
            @Override public void afterCompletion(HttpServletRequest req,HttpServletResponse res,Object handler,Exception ex) {
                if ("GET".equals(req.getMethod())) return;
                Actor actor=(Actor)req.getAttribute("actor");
                audit.info("操作人={} 方法={} 接口={} 结果={}",actor==null?"anonymous":actor.ref(),
                        req.getMethod(),req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),res.getStatus());
            }
        }).addPathPatterns("/api/**").excludePathPatterns("/api/health");
    }
}
