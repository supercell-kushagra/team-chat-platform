package com.teamchat.platform.common.security;

import com.teamchat.platform.common.web.RequestLogFilter;

import jakarta.servlet.DispatcherType;

import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * Session-based security for a same-origin single-page app (ARCHITECTURE §12).
 *
 * <ul>
 *   <li>The session lives in PostgreSQL (Spring Session JDBC), so it survives a restart and both
 *       app instances can read it: no sticky sessions are needed.</li>
 *   <li>CSRF protection uses the SPA pattern: the token is sent in a readable {@code XSRF-TOKEN}
 *       cookie and the frontend echoes it in the {@code X-XSRF-TOKEN} header.</li>
 *   <li>Unauthenticated API calls get 401 instead of a redirect to a login page.</li>
 *   <li>Anything not explicitly listed is denied.</li>
 * </ul>
 *
 * <p>There are no platform-wide roles: what a user may do depends on their role in each workspace,
 * which the workspace module checks per request (PRD 2).
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
        http
            .authorizeHttpRequests(auth -> auth
                // The servlet container forwards errors (e.g. a CSRF 403) to /error. Without this,
                // that forward is itself denied and the client sees 401 instead of the real status
                // (project 1, handbook Bug 2).
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers("/api/auth/register", "/api/auth/login", "/api/auth/csrf").permitAll()
                // Both sign the visitor in, as a demo account.
                .requestMatchers(HttpMethod.POST, "/api/demo", "/api/demo/join").permitAll()
                .requestMatchers("/actuator/health/readiness", "/readyz").permitAll()
                // Matches only on the management port, which nothing outside the server's internal network
                // reaches (ARCHITECTURE §13).
                .requestMatchers(EndpointRequest.toAnyEndpoint()).permitAll()
                .requestMatchers("/api/**").authenticated()
                // The WebSocket handshake is a GET carrying the session cookie. Its origin and
                // workspace membership are checked by the realtime module (WebSocketConfig).
                .requestMatchers("/ws").authenticated()
                .anyRequest().denyAll())
            .addFilterAfter(new RequestLogFilter(), SecurityContextHolderFilter.class)
            .csrf(csrf -> csrf.spa())
            .securityContext(context -> context.securityContextRepository(securityContextRepository()))
            .exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
            .logout(logout -> logout
                .logoutUrl("/api/auth/logout")
                .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable());
        return http.build();
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        // Delegating encoder: BCrypt today, with the algorithm stored in the hash so it can change later.
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    AuthenticationManager authenticationManager(UserDetailsService userDetailsService, PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(provider);
    }
}
