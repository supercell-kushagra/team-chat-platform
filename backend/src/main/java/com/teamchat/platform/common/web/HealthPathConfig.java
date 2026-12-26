package com.teamchat.platform.common.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Health checks and metrics have their own port, which only the server's internal network reaches
 * ({@code management.server.port}). But load balancers must ask the port that serves the users: that one
 * may be stuck while the other still answers. So readiness is offered on both, here under the address it
 * always had. A web container of the previous version, still running during a deploy, asks there too.
 */
@Configuration(proxyBeanMethods = false)
class HealthPathConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/actuator/health/readiness").setViewName("forward:/readyz");
    }
}
