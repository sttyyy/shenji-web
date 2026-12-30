package cn.shenji.web.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class LocalOriginFilter extends OncePerRequestFilter {
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        if (request.getRequestURI().startsWith("/api/")) {
            String origin = request.getHeader("Origin");
            if (origin != null && !allowedOrigin(origin)) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "请求来源须为本机工作台");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private boolean allowedOrigin(String origin) {
        try {
            URI uri = URI.create(origin);
            return "http".equals(uri.getScheme()) && uri.getHost() != null
                    && LOCAL_HOSTS.contains(uri.getHost()) && uri.getUserInfo() == null;
        } catch (IllegalArgumentException failure) {
            return false;
        }
    }
}
