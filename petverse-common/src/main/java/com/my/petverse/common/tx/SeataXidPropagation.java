package com.my.petverse.common.tx;

import feign.RequestInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.seata.core.context.RootContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Seata XID 跨服务透传。
 *
 * Seata 全局事务依赖 XID 串联各分支：TM 开启全局事务后把 XID 放进 {@link RootContext}，
 * RM 执行 SQL 时取出 XID 向 TC 注册分支。该上下文是 ThreadLocal 的，服务间通过 HTTP 调用时
 * 默认不会传递——XID 一旦断链，下游的写入就不属于这个全局事务，回滚时无法一并撤销。
 *
 * 透传方式：
 * - 出站：Feign 调用时把当前 XID 写进 {@code TX_XID} 请求头（见本类）；
 * - 入站：收到请求后取出 XID 绑定到当前线程，请求结束解绑（见 {@link SeataXidWebConfig}）。
 *
 * 头名采用 Seata 官方约定 {@code TX_XID}，重复绑定是幂等的。
 *
 * {@code @ConditionalOnClass} 让未引入 Seata 的服务（user/pet/space 等）自动跳过本配置。
 */
@Slf4j
@Configuration
@ConditionalOnClass(RootContext.class)
public class SeataXidPropagation {

    /** Seata 全局事务 ID 的请求头名，与官方 TransactionPropagationInterceptor 保持一致 */
    public static final String HEADER_XID = "TX_XID";

    /** 出站：把当前线程的 XID 透传给下游服务的 Feign 客户端 */
    @Bean
    public RequestInterceptor seataXidFeignInterceptor() {
        return template -> {
            String xid = RootContext.getXID();
            if (StringUtils.hasText(xid)) {
                template.header(HEADER_XID, xid);
            }
        };
    }

    /**
     * XID 入站拦截器：绑定 → 执行业务 → 解绑。
     * 独立成静态类，只有本配置生效时才会被实例化，避免未引入 Seata 的服务加载到 RootContext
     */
    static class SeataXidInterceptor implements HandlerInterceptor {

        /** 请求属性标记，避免把"没带 XID"的请求也去解绑 */
        private static final String ATTR_BOUND = "petverse.seata.xid.bound";

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            String xid = request.getHeader(HEADER_XID);
            if (StringUtils.hasText(xid)) {
                // 同线程重入时 bind 幂等，直接覆盖即可
                RootContext.bind(xid);
                request.setAttribute(ATTR_BOUND, Boolean.TRUE);
                log.debug("已绑定入站 XID：{}", xid);
            }
            return true;
        }

        @Override
        public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                    Object handler, Exception ex) {
            if (Boolean.TRUE.equals(request.getAttribute(ATTR_BOUND))) {
                // 必须解绑：Tomcat 线程会被复用，残留的 XID 会把后续无关请求拖进这个全局事务
                String remaining = RootContext.unbind();
                request.removeAttribute(ATTR_BOUND);
                if (remaining != null) {
                    log.debug("已解绑入站 XID：{}", remaining);
                }
            }
        }
    }
}
