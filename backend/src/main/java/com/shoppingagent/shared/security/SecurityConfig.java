package com.shoppingagent.shared.security;

import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    /**
     * Danh sách origin được phép gọi API, cấu hình qua biến môi trường CORS_ALLOWED_ORIGINS.
     * Cấm dùng wildcard "*" khi allowCredentials=true.
     */
    @Value("${cors.allowed-origins:http://localhost:5173,http://127.0.0.1:5173,http://localhost:3000,http://127.0.0.1:3000}")
    private List<String> allowedOrigins;

    @Value("${security.swagger.public:false}")
    private boolean swaggerPublic;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        List<String> cleanOrigins = allowedOrigins == null
                ? List.of()
                : allowedOrigins.stream()
                .filter(o -> o != null && !o.isBlank())
                .map(String::trim)
                .toList();

        if (cleanOrigins.isEmpty() || cleanOrigins.stream().anyMatch("*"::equals)) {
            throw new IllegalStateException(
                    "CẤU HÌNH BẢO MẬT THẤT BẠI: CORS_ALLOWED_ORIGINS không được để trống hoặc dùng wildcard '*' khi bật allowCredentials=true.");
        }

        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(cleanOrigins);
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "Origin", "X-Requested-With"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::deny)
                        .contentTypeOptions(Customizer.withDefaults())
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .httpStrictTransportSecurity(hsts -> hsts
                                .includeSubDomains(true)
                                .maxAgeInSeconds(31536000))
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json;charset=UTF-8");
                            response.getWriter().write("{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"Bạn cần đăng nhập để thực hiện thao tác này\"}");
                        })
                        .accessDeniedHandler((request, response, accessDeniedException) -> {
                            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            response.setContentType("application/json;charset=UTF-8");
                            response.getWriter().write("{\"status\":403,\"error\":\"Forbidden\",\"message\":\"Bạn không có quyền truy cập tài nguyên này (yêu cầu quyền ADMIN)\"}");
                        })
                )
                .authorizeHttpRequests(auth -> {
                    // Cho phép preflight CORS OPTIONS requests & error dispatch
                    auth.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll();
                    auth.requestMatchers("/error", "/api/error").permitAll();

                    // Auth endpoints (BỎ /auth/register trực tiếp để bắt buộc đi qua luồng OTP)
                    auth.requestMatchers(HttpMethod.POST,
                            "/auth/login",
                            "/auth/register-initiate",
                            "/auth/register-verify",
                            "/auth/resend-otp",
                            "/auth/forgot-password",
                            "/auth/reset-password",
                            "/auth/refresh",
                            "/auth/logout"
                    ).permitAll();

                    // Authenticated personal review history (must come before public /reviews/**)
                    auth.requestMatchers(HttpMethod.GET, "/reviews/my").authenticated();

                    // Public reads
                    auth.requestMatchers(HttpMethod.GET, "/categories/**", "/products/**", "/reviews/**").permitAll();

                    // Public search (có rate-limit ở Controller)
                    auth.requestMatchers(HttpMethod.POST, "/search").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/products/*/ask-ai").permitAll();

                    // Đăng review bắt buộc phải đăng nhập
                    auth.requestMatchers(HttpMethod.POST, "/products/*/reviews").authenticated();

                    // Quản lý yêu thích yêu cầu đăng nhập
                    auth.requestMatchers("/favorites/**").authenticated();

                    // Health check công khai tối thiểu; các actuator khác yêu cầu ADMIN
                    auth.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll();
                    auth.requestMatchers("/actuator/**").hasRole("ADMIN");

                    // Swagger chỉ mở công khai ở dev khi bật security.swagger.public=true
                    if (swaggerPublic) {
                        auth.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                    } else {
                        auth.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").hasRole("ADMIN");
                    }

                    // Admin Only endpoints
                    auth.requestMatchers("/admin/**").hasRole("ADMIN");
                    auth.requestMatchers(HttpMethod.POST, "/products/**", "/categories/**").hasRole("ADMIN");
                    auth.requestMatchers(HttpMethod.PUT, "/products/**", "/categories/**").hasRole("ADMIN");
                    auth.requestMatchers(HttpMethod.DELETE, "/products/**", "/categories/**").hasRole("ADMIN");
                    auth.requestMatchers("/seed/**").hasRole("ADMIN");

                    // Authenticated endpoints
                    auth.requestMatchers("/auth/me", "/auth/sessions/**", "/auth/change-password").authenticated();

                    // Everything else requires authentication
                    auth.anyRequest().authenticated();
                })
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
