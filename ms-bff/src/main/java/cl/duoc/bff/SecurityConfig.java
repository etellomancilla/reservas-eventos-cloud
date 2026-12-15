package cl.duoc.bff;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.SecurityFilterChain;

/**
 * El BFF atiende a los usuarios finales del frontend. Sus tokens los emite Azure AD B2C con el flujo
 * de usuario de registro e inicio de sesión (B2C_1_signupsignin) para la app tienda-api.
 *
 * <ul>
 *   <li>Permisos delegados (claim scp): Eventos.Leer y Compras.Crear -> SCOPE_x.
 *   <li>Roles: todo usuario es CLIENTE; si su atributo Cargo (claim jobTitle) es ADMIN, también es
 *       ADMIN.
 * </ul>
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {
  private static final Pattern GUID =
      Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
  private static final Pattern NOMBRE = Pattern.compile("^[a-z0-9-]{3,60}$");

  @Value("${bff.scope-leer}")
  String scopeLeer;

  @Value("${bff.scope-comprar}")
  String scopeComprar;

  @Value("${bff.rol-admin}")
  String rolAdmin;

  @Bean
  SecurityFilterChain api(HttpSecurity http, ObjectMapper json) throws Exception {
    String leer = "SCOPE_" + scopeLeer, comprar = "SCOPE_" + scopeComprar;
    http.csrf(c -> c.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            a -> {
              a.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**")
                  .permitAll();
              a.requestMatchers(HttpMethod.GET, "/api/bff/me").authenticated();
              a.requestMatchers(HttpMethod.GET, "/api/bff/eventos").hasAuthority(leer);
              a.requestMatchers(HttpMethod.POST, "/api/bff/eventos").hasRole("ADMIN");
              a.requestMatchers(HttpMethod.POST, "/api/bff/compras/procesar").hasRole("ADMIN");
              a.requestMatchers(HttpMethod.GET, "/api/bff/colas").hasRole("ADMIN");
              a.requestMatchers("/api/bff/compras", "/api/bff/compras/**").hasAuthority(comprar);
              a.anyRequest().denyAll();
            })
        .oauth2ResourceServer(
            o ->
                o.jwt(j -> j.jwtAuthenticationConverter(b2cAuthorities(rolAdmin)))
                    .authenticationEntryPoint(
                        (req, res, ex) -> {
                          new BearerTokenAuthenticationEntryPoint().commence(req, res, ex);
                          write(json, res, 401, "Inicia sesión: token de Azure AD B2C ausente, inválido o expirado");
                        })
                    .accessDeniedHandler(
                        (req, res, ex) -> {
                          new BearerTokenAccessDeniedHandler().handle(req, res, ex);
                          write(json, res, 403, "Tu usuario no tiene el permiso o rol que exige esta operación");
                        }))
        .httpBasic(b -> b.disable())
        .formLogin(f -> f.disable())
        .logout(l -> l.disable());
    return http.build();
  }

  /** Firma (JWKS del flujo de usuario), expiración, emisor B2C y audiencia tienda-api. */
  @Bean
  JwtDecoder jwtDecoder(
      @Value("${b2c.tenant-name}") String tenantName,
      @Value("${b2c.tenant-id}") String tenantId,
      @Value("${b2c.policy}") String policy,
      @Value("${b2c.api-client-id}") String apiClientId) {
    if (!NOMBRE.matcher(tenantName).matches()
        || !policy.matches("[A-Za-z0-9_]{3,80}")
        || !GUID.matcher(tenantId).matches()
        || !GUID.matcher(apiClientId).matches())
      throw new IllegalStateException(
          "Configura B2C_TENANT_NAME, B2C_POLICY, AZURE_TENANT_ID y B2C_API_CLIENT_ID (app tienda-api de Azure AD B2C)");
    var decoder =
        NimbusJwtDecoder.withJwkSetUri(
                "https://" + tenantName + ".b2clogin.com/" + tenantName + ".onmicrosoft.com/"
                    + policy + "/discovery/v2.0/keys")
            .build();
    decoder.setJwtValidator(validator(tenantName, tenantId, policy, apiClientId));
    return decoder;
  }

  /**
   * Emisores válidos del flujo de usuario. El formato tfp (incluye la política) es el que usa el
   * autorizador JWT del API Gateway para descubrir las claves; se elige en el flujo de usuario >
   * Propiedades > Configuración de compatibilidad de tokens.
   */
  static OAuth2TokenValidator<Jwt> validator(
      String tenantName, String tenantId, String policy, String apiClientId) {
    var host = "https://" + tenantName + ".b2clogin.com/";
    var issuers =
        Set.of(
            (host + tenantId + "/v2.0/").toLowerCase(Locale.ROOT),
            (host + "tfp/" + tenantId + "/" + policy + "/v2.0/").toLowerCase(Locale.ROOT));
    OAuth2TokenValidator<Jwt> iss =
        jwt ->
            jwt.getIssuer() != null
                    && issuers.contains(jwt.getIssuer().toString().toLowerCase(Locale.ROOT))
                ? OAuth2TokenValidatorResult.success()
                : failure("Emisor no corresponde al flujo de usuario de Azure AD B2C");
    OAuth2TokenValidator<Jwt> aud =
        jwt ->
            jwt.getAudience() != null && jwt.getAudience().contains(apiClientId)
                ? OAuth2TokenValidatorResult.success()
                : failure("El token no fue emitido para tienda-api (aud)");
    return new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(), iss, aud);
  }

  static JwtAuthenticationConverter b2cAuthorities(String rolAdmin) {
    var scopes = new JwtGrantedAuthoritiesConverter();
    scopes.setAuthoritiesClaimName("scp");
    var converter = new JwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(
        jwt -> {
          Collection<GrantedAuthority> all = new ArrayList<>(scopes.convert(jwt));
          all.add(new SimpleGrantedAuthority("ROLE_CLIENTE"));
          if (rolAdmin.equalsIgnoreCase(String.valueOf(jwt.getClaimAsString("jobTitle")).strip()))
            all.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
          return all;
        });
    return converter;
  }

  private static OAuth2TokenValidatorResult failure(String message) {
    return OAuth2TokenValidatorResult.failure(
        new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, message, null));
  }

  private static void write(ObjectMapper json, HttpServletResponse res, int status, String message)
      throws java.io.IOException {
    res.setStatus(status);
    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
    json.writeValue(
        res.getOutputStream(),
        Map.of("status", status, "message", message, "timestamp", Instant.now().toString()));
  }
}
