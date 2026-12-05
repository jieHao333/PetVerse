package com.my.petverse.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.my.petverse.gateway.util.JwtUtil;
import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 网关 JWT 鉴权过滤器
 * 除白名单路径外，所有请求必须携带有效令牌；游客例外——auth.public-get-paths 里的 GET 接口
 * （圈子与商城的浏览类接口）可无令牌访问，携带有效令牌时仍会解析并注入身份，保证点赞状态等个性化字段正常；
 * 先剥离客户端携带的 X-User-Id/X-User-Role 请求头防止伪造，
 * 校验令牌后再把解析出的用户ID与角色注入请求头透传给下游服务；
 * 同时拦截外部对内部接口（/internal/）的访问，并对管理端/商家端路径做角色校验
 */
@Component
@RequiredArgsConstructor
public class AuthGlobalFilter implements GlobalFilter, Ordered {

    /** 令牌前缀 */
    private static final String BEARER_PREFIX = "Bearer ";

    /** 透传用户ID的请求头名称 */
    private static final String HEADER_USER_ID = "X-User-Id";

    /** 透传用户角色的请求头名称 */
    private static final String HEADER_USER_ROLE = "X-User-Role";

    /** 管理员角色编码 */
    private static final String ROLE_ADMIN = "ADMIN";

    /** 商家角色编码 */
    private static final String ROLE_MERCHANT = "MERCHANT";

    /** 多角色分隔符（user.role 以逗号分隔存储多个角色，如 "USER,ADMIN"） */
    private static final String ROLE_SEPARATOR = ",";

    private final JwtUtil jwtUtil;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 免鉴权路径白名单，逗号分隔，支持前缀匹配 */
    @Value("${auth.whitelist-paths:/api/user/login,/api/user/register}")
    private String whitelistPaths;

    /**
     * 游客可匿名读取的接口，逗号分隔，支持 Ant 风格通配（? 单层、* 单层、** 多层）。
     * 只对 GET 生效，写操作仍要求登录；用 Ant 精确匹配而非前缀匹配，
     * 避免放开 /api/space 时把 POST/PUT/DELETE 等写接口一起放进来的越权风险
     */
    @Value("${auth.public-get-paths:}")
    private String publicGetPaths;

    private final AntPathMatcher antPathMatcher = new AntPathMatcher();

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        // 内部接口仅供服务间 Feign 调用，禁止经网关从外部访问
        if (path.contains("/internal/")) {
            return forbidden(exchange, "禁止访问内部接口");
        }
        // 剥离客户端自带的身份头防止伪造，下游只认网关注入或服务间透传的值
        ServerWebExchange sanitized = exchange.mutate()
                .request(exchange.getRequest().mutate()
                        .headers(headers -> {
                            headers.remove(HEADER_USER_ID);
                            headers.remove(HEADER_USER_ROLE);
                        })
                        .build())
                .build();
        // 白名单路径直接放行
        if (isWhitelist(path)) {
            return chain.filter(sanitized);
        }
        // 校验 Authorization: Bearer <token>
        String token = resolveToken(sanitized.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        boolean guestReadable = HttpMethod.GET.equals(exchange.getRequest().getMethod()) && isPublicGet(path);
        if (!StringUtils.hasText(token)) {
            // 游客读公开数据：不放行身份头，下游按未登录取默认值（如点赞状态、是否可评价）
            if (guestReadable) {
                return chain.filter(sanitized);
            }
            return unauthorized(exchange, "未登录");
        }
        Long userId;
        String role;
        try {
            Claims claims = jwtUtil.parseToken(token);
            userId = Long.valueOf(claims.getSubject());
            // 存量令牌可能无 role 声明，缺省按普通用户处理
            String claimRole = claims.get("role", String.class);
            role = StringUtils.hasText(claimRole) ? claimRole : "USER";
        } catch (Exception e) {
            // 令牌失效时公开只读接口降级为游客，页面不至于整块报错
            if (guestReadable) {
                return chain.filter(sanitized);
            }
            return unauthorized(exchange, "登录已失效，请重新登录");
        }
        // 管理端接口仅限管理员访问（角色取自令牌签发时刻，变更角色后需重新登录）
        if (path.startsWith("/api/shop/admin") && !hasRole(role, ROLE_ADMIN)) {
            return forbidden(exchange, "无管理员权限，若刚变更角色请退出后重新登录");
        }
        // 优惠券管理端接口仅限管理员访问
        if (path.startsWith("/api/promotion/admin") && !hasRole(role, ROLE_ADMIN)) {
            return forbidden(exchange, "无管理员权限，若刚变更角色请退出后重新登录");
        }
        // 数据中台管理端接口仅限管理员访问
        if (path.startsWith("/api/data/admin") && !hasRole(role, ROLE_ADMIN)) {
            return forbidden(exchange, "无管理员权限，若刚变更角色请退出后重新登录");
        }
        // AI 扩展管理端接口（MCP / Skill 配置）仅限管理员访问
        if (path.startsWith("/api/ai/admin") && !hasRole(role, ROLE_ADMIN)) {
            return forbidden(exchange, "无管理员权限，若刚变更角色请退出后重新登录");
        }
        // 商家端接口仅限商家/管理员访问（拥有任一角色即可，不要求单一角色）
        if (path.startsWith("/api/shop/merchant")
                && !hasRole(role, ROLE_MERCHANT) && !hasRole(role, ROLE_ADMIN)) {
            return forbidden(exchange, "无商家权限，若刚通过入驻审批请退出后重新登录");
        }
        // 透传用户ID与角色给下游服务
        ServerHttpRequest request = sanitized.getRequest().mutate()
                .header(HEADER_USER_ID, String.valueOf(userId))
                .header(HEADER_USER_ROLE, role)
                .build();
        return chain.filter(sanitized.mutate().request(request).build());
    }

    /** 从请求头中解析 Bearer 令牌 */
    private String resolveToken(String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith(BEARER_PREFIX)) {
            return null;
        }
        return authorization.substring(BEARER_PREFIX.length()).trim();
    }

    /**
     * 判断角色串中是否包含指定角色。
     * <p>
     * 网关模块不依赖 petverse-common，因此在此本地实现：user.role 以逗号分隔存储多角色
     * （如 "USER,ADMIN"），只要其中任一角色匹配即视为拥有该角色
     *
     * @param roles  逗号分隔的角色串
     * @param target 目标角色编码
     */
    private boolean hasRole(String roles, String target) {
        if (!StringUtils.hasText(roles) || !StringUtils.hasText(target)) {
            return false;
        }
        for (String part : roles.split(ROLE_SEPARATOR)) {
            if (target.equals(part.trim())) {
                return true;
            }
        }
        return false;
    }

    /** 判断路径是否命中白名单（支持前缀匹配） */
    private boolean isWhitelist(String path) {
        List<String> paths = Arrays.stream(whitelistPaths.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .collect(Collectors.toList());
        for (String whitelist : paths) {
            if (path.equals(whitelist) || path.startsWith(whitelist)) {
                return true;
            }
        }
        return false;
    }

    /** 判断路径是否命中游客可读列表（Ant 风格模式逐个比对） */
    private boolean isPublicGet(String path) {
        if (!StringUtils.hasText(publicGetPaths)) {
            return false;
        }
        return Arrays.stream(publicGetPaths.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .anyMatch(pattern -> antPathMatcher.match(pattern, path));
    }

    /** 返回 401 统一 JSON 结果 */
    private Mono<Void> unauthorized(ServerWebExchange exchange, String msg) {
        return writeJson(exchange, HttpStatus.UNAUTHORIZED, 401, msg);
    }

    /** 返回 403 统一 JSON 结果 */
    private Mono<Void> forbidden(ServerWebExchange exchange, String msg) {
        return writeJson(exchange, HttpStatus.FORBIDDEN, 403, msg);
    }

    /** 写出统一 JSON 错误响应 */
    private Mono<Void> writeJson(ServerWebExchange exchange, HttpStatus status, int code, String msg) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body;
        try {
            // Map.of 不允许 null 值且含 null 会推断失败，改用 LinkedHashMap
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("code", code);
            result.put("msg", msg);
            result.put("data", null);
            body = objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            body = "{\"code\":" + code + ",\"msg\":\"" + msg + "\",\"data\":null}";
        }
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
