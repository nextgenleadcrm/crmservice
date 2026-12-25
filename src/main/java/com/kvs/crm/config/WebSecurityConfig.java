package com.kvs.crm.config;

import com.kvs.core.config.security.JwtAuthenticationEntryPoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.config.security.JwtAuthenticationFilter;
import com.kvs.crm.auth.mobile.MobilePaths;
import com.kvs.crm.auth.service.SessionGuard;
import com.kvs.crm.domain.HostRules;
import com.kvs.crm.domain.HostTenantGuard;
import jakarta.servlet.DispatcherType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Same pattern as the School ERP services: stateless, ms-core's JWT filter, method security for permission codes.
 * Only sign-in, the webhooks and the health probe are open; everything else needs a bearer token.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@Slf4j
public class WebSecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final JwtAuthenticationEntryPoint jwtAuthenticationEntryPoint;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final HostRules hostRules;

    public WebSecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter,
                             JwtAuthenticationEntryPoint jwtAuthenticationEntryPoint,
                             JdbcTemplate jdbc, ObjectMapper json, HostRules hostRules) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.jwtAuthenticationEntryPoint = jwtAuthenticationEntryPoint;
        this.jdbc = jdbc;
        this.json = json;
        this.hostRules = hostRules;
        log.info("WebSecurityConfig initialized for crmservice");
    }

    /** The JWT filter runs once, inside the security chain, not again as a plain servlet filter. */
    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtFilterRegistration(JwtAuthenticationFilter filter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(jwtAuthenticationEntryPoint))
                .authorizeHttpRequests(auth -> auth
                        // Permit container ASYNC/ERROR dispatches (e.g. SseEmitter timeout/disconnect after response commit)
                        // so Spring Security does not throw AccessDeniedException on an already-committed stream.
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR)
                        .permitAll()
                        .requestMatchers(EndpointRequest.to("health"))
                        .permitAll()
                        .requestMatchers("/api/v1/auth/login", "/api/v1/auth/password-recovery/*", "/api/v1/public/webhooks/**")
                        .permitAll()
                        // The mobile app's sign-in, refresh, sign-out and version check; the rest of /auth/mobile needs a token
                        .requestMatchers(MobilePaths.PUBLIC.stream().map(AntPathRequestMatcher::antMatcher).toArray(RequestMatcher[]::new))
                        .permitAll()
                        // Sign-in branding and Caddy's certificate check: public, and answered by DomainController
                        .requestMatchers(AntPathRequestMatcher.antMatcher("/api/v1/auth/branding"),
                                AntPathRequestMatcher.antMatcher("/api/v1/auth/branding/logo"),
                                AntPathRequestMatcher.antMatcher("/api/v1/auth/tls-allowed"))
                        .permitAll()
                        .anyRequest().authenticated())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new SessionGuard(jdbc, json), UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new HostTenantGuard(hostRules, json), SessionGuard.class);

        return http.build();
    }
}
