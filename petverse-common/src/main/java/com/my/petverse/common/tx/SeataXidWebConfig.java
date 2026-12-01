package com.my.petverse.common.tx;

import org.apache.seata.core.context.RootContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 入站 XID 绑定配置：把服务间调用带过来的 {@code TX_XID} 恢复到当前线程，
 * 使本服务的 SQL 写入能注册到上游发起的同一个全局事务，从而被统一回滚。
 * <p>
 * 顺序设为 -100，排在 {@code UserContextInterceptor}（默认 0）之前：
 * XID 与用户身份互不依赖，先绑定便于任意后续组件读取。
 */
@Configuration
@ConditionalOnClass({RootContext.class, WebMvcConfigurer.class})
public class SeataXidWebConfig implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SeataXidPropagation.SeataXidInterceptor())
                .addPathPatterns("/**")
                .order(-100);
    }
}
