package com.reservehub;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Configuration
class Security {
  static final String ISSUER = "reservehub";

  @Bean
  SecretKey key(@Value("${JWT_SECRET}") String secret) {
    if (secret.length() < 32)
      throw new IllegalStateException("JWT_SECRET must have at least 32 characters");
    return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
  }

  @Bean
  JwtDecoder decoder(SecretKey key) {
    var d = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    d.setJwtValidator(
        new DelegatingOAuth2TokenValidator<>(
            new JwtTimestampValidator(Duration.ZERO),
            new JwtIssuerValidator(ISSUER),
            new JwtClaimValidator<Instant>("exp", Objects::nonNull)));
    return d;
  }

  @Bean
  JwtEncoder encoder(SecretKey key) {
    return new NimbusJwtEncoder(new ImmutableSecret<>(key));
  }

  @Bean
  BCryptPasswordEncoder hash() {
    return new BCryptPasswordEncoder(10);
  }

  @Bean
  ApplicationRunner bootstrap(
      JdbcTemplate db, BCryptPasswordEncoder hash, @Value("${ADMIN_PASSWORD}") String password) {
    return args -> {
      if (password.length() < 16)
        throw new IllegalStateException("Administrator password too short");
      db.update(
          "insert into accounts(id,name,password_hash,role) values(gen_random_uuid(),'admin',?,'ADMIN') on conflict(name) do nothing",
          hash.encode(password));
    };
  }

  @Bean
  SecurityFilterChain web(HttpSecurity http) throws Exception {
    var roles = new JwtGrantedAuthoritiesConverter();
    roles.setAuthoritiesClaimName("role");
    roles.setAuthorityPrefix("ROLE_");
    var converter = new JwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(roles);
    return http.csrf(c -> c.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            r ->
                r.requestMatchers(
                        "/",
                        "/index.html",
                        "/favicon.ico",
                        "/error",
                        "/api/v1/auth/**",
                        "/actuator/health/**",
                        "/swagger-ui/**",
                        "/swagger-ui.html",
                        "/v3/api-docs/**")
                    .permitAll()
                    .requestMatchers("/api/v1/admin/**", "/actuator/**")
                    .hasRole("ADMIN")
                    .anyRequest()
                    .authenticated())
        .oauth2ResourceServer(r -> r.jwt(j -> j.jwtAuthenticationConverter(converter)))
        .build();
  }
}

@RestController
@RequestMapping("/api/v1/auth")
class Login {
  record Credentials(
      @NotBlank @Pattern(regexp = "[a-zA-Z0-9_.-]{3,64}") String name,
      @NotBlank @Size(min = 12, max = 72) String password) {}

  final Accounts accounts;
  final BCryptPasswordEncoder hash;
  final JwtEncoder encoder;

  @Value("${TOKEN_SECONDS:1800}")
  int seconds;

  Login(Accounts a, BCryptPasswordEncoder h, JwtEncoder e) {
    accounts = a;
    hash = h;
    encoder = e;
  }

  @PostMapping("/register")
  @ResponseStatus(HttpStatus.CREATED)
  public Map<String, Object> register(@RequestBody @Valid Credentials body) {
    if (body.password().getBytes(StandardCharsets.UTF_8).length > 72
        || "admin".equalsIgnoreCase(body.name())) throw new IllegalArgumentException();
    Account account =
        accounts.save(
            new Account(
                body.name().toLowerCase(Locale.ROOT), hash.encode(body.password()), "USER"));
    return Map.of("id", account.id, "role", account.role);
  }

  @PostMapping("/login")
  public Map<String, Object> login(@RequestBody @Valid Credentials body) {
    var a =
        accounts
            .findByName(body.name().toLowerCase(Locale.ROOT))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    if (body.password().getBytes(StandardCharsets.UTF_8).length > 72
        || !hash.matches(body.password(), a.passwordHash))
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    Instant now = Instant.now();
    var claims =
        JwtClaimsSet.builder()
            .issuer(Security.ISSUER)
            .subject(a.id.toString())
            .issuedAt(now)
            .expiresAt(now.plusSeconds(seconds))
            .claim("role", a.role)
            .build();
    String token =
        encoder
            .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
            .getTokenValue();
    return Map.of("access_token", token, "expires_in", seconds, "role", a.role);
  }
}
