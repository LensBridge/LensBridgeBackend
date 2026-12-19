package com.ibrasoft.lensbridge.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AccountExpiredException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;

import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.ibrasoft.lensbridge.security.jwt.AuthEntryPointJwt;
import com.ibrasoft.lensbridge.security.jwt.AuthTokenFilter;
import com.ibrasoft.lensbridge.security.services.UserDetailsServiceImpl;

import java.util.Arrays;

@Configuration
@EnableMethodSecurity
public class WebSecurityConfig {
  @Autowired
  UserDetailsServiceImpl userDetailsService;

  @Autowired
  private AuthEntryPointJwt unauthorizedHandler;

  @Value("${frontend.baseurl}")
  private String frontendBaseUrl;

  @Bean
  public AuthTokenFilter authenticationJwtTokenFilter() {
    return new AuthTokenFilter();
  }

  @Bean
  public DaoAuthenticationProvider authenticationProvider() {
    return buildAuthenticationProvider(userDetailsService, passwordEncoder());
  }

  /**
   * An unverified account is a disabled one. Spring checks "disabled" before the password by
   * default, which tells anyone who types an email whether it belongs to an unverified account.
   * Here the password is checked first, so only its owner learns they still have to verify.
   */
  static DaoAuthenticationProvider buildAuthenticationProvider(UserDetailsService userDetailsService,
                                                               PasswordEncoder passwordEncoder) {
    DaoAuthenticationProvider authProvider = new DaoAuthenticationProvider(userDetailsService);
    authProvider.setPasswordEncoder(passwordEncoder);
    authProvider.setPreAuthenticationChecks(user -> {
      if (!user.isAccountNonLocked()) throw new LockedException("User account is locked");
      if (!user.isAccountNonExpired()) throw new AccountExpiredException("User account has expired");
    });
    authProvider.setPostAuthenticationChecks(user -> {
      if (!user.isEnabled()) throw new DisabledException("User account is not verified");
      if (!user.isCredentialsNonExpired()) throw new CredentialsExpiredException("User credentials have expired");
    });
    return authProvider;
  }

  @Bean
  public AuthenticationManager authenticationManager(AuthenticationConfiguration authConfig) throws Exception {
    return authConfig.getAuthenticationManager();
  }

  @Bean
  public PasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder();
  }

  @Bean
  public CorsConfigurationSource corsConfigurationSource() {
    CorsConfiguration configuration = new CorsConfiguration();
    configuration.setAllowedOrigins(Arrays.asList(frontendBaseUrl));
    configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
    configuration.setAllowedHeaders(Arrays.asList("*"));
    // So the admin frontend can read a download's filename, and what a USB kit lacks, from fetch().
    configuration.setExposedHeaders(Arrays.asList("Content-Disposition", "X-Usb-Kit-Omitted"));
    configuration.setAllowCredentials(true);
    
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/api/**", configuration);
    return source;
  }

  @Bean
  public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
    http.cors(cors -> cors.configurationSource(corsConfigurationSource())) 
        .csrf(csrf -> csrf.disable())
        .exceptionHandling(exception -> exception.authenticationEntryPoint(unauthorizedHandler))
        .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth.requestMatchers("/actuator/health").permitAll()
            .requestMatchers("/api/gallery/**").permitAll()
            .requestMatchers("/api/auth/**").permitAll()
            .requestMatchers("/api/events/**").permitAll()
            .requestMatchers("/api/agent/enroll").permitAll()
            .requestMatchers("/api/agent/claim").permitAll()
            .requestMatchers("/api/agent/ws").permitAll()
            // Public keys, and device-signed requests authenticated in the controller.
            .requestMatchers("/api/agent/signing-keys").permitAll()
            .requestMatchers("/api/agent/content-bundle").permitAll()
            .requestMatchers("/api/agent/weather").permitAll()
            .requestMatchers("/api/dashboard/ws/**").permitAll()
            // Disable these endpoints in production; they are only for local dev and CI.
            .requestMatchers("/swagger-ui/**", "/swagger-ui.html",
                "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/**").permitAll()
            .anyRequest().authenticated());

    http.authenticationProvider(authenticationProvider());

    http.addFilterBefore(authenticationJwtTokenFilter(), UsernamePasswordAuthenticationFilter.class);

    return http.build();
  }
}
