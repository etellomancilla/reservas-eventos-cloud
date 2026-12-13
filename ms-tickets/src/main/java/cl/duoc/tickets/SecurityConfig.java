package cl.duoc.tickets;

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
 * Todos los endpoints exigen un JWT emitido por Azure AD (Microsoft Entra ID) para esta API
 * y un App Role (claim roles) según el endpoint.
 * Solo /actuator/health queda público para que el despliegue compruebe el arranque.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {
  private static final Pattern GUID =
      Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

  // Tickets.Descarga: solo descargar tickets. Tickets.Gestion: el resto de los endpoints.
  @Value("${azure.role-descarga:Tickets.Descarga}")
  String roleDescarga;

  @Value("${azure.role-gestion:Tickets.Gestion}")
  String roleGestion;

  @Bean
  SecurityFilterChain api(HttpSecurity http, ObjectMapper json) throws Exception {
    http.csrf(c -> c.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            a -> {
              a.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**")
                  .permitAll();
              a.requestMatchers(HttpMethod.GET, "/api/tickets/descarga", "/api/tickets/*/archivo")
                  .hasRole(roleDescarga);
              a.anyRequest().hasRole(roleGestion);
            })
        .oauth2ResourceServer(
            o ->
                o.jwt(j -> j.jwtAuthenticationConverter(azureAuthorities()))
                    .authenticationEntryPoint(
                        (req, res, ex) -> {
                          new BearerTokenAuthenticationEntryPoint().commence(req, res, ex);
                          write(json, res, 401, "Token JWT de Azure AD ausente, inválido o expirado");
                        })
                    .accessDeniedHandler(
                        (req, res, ex) -> {
                          new BearerTokenAccessDeniedHandler().handle(req, res, ex);
                          write(
                              json,
                              res,
                              403,
                              "Rol insuficiente: las descargas exigen "
                                  + roleDescarga
                                  + " y el resto de los endpoints "
                                  + roleGestion);
                        }))
        .httpBasic(b -> b.disable())
        .formLogin(f -> f.disable())
        .logout(l -> l.disable());
    return http.build();
  }

  /** Valida firma (JWKS de Azure), expiración, emisor, tenant y audiencia. */
  @Bean
  JwtDecoder jwtDecoder(
      @Value("${azure.tenant-id:}") String tenantId,
      @Value("${azure.client-id:}") String clientId,
      @Value("${azure.app-id-uri:}") String appIdUri) {
    if (!GUID.matcher(tenantId).matches() || !GUID.matcher(clientId).matches())
      throw new IllegalStateException(
          "Configura AZURE_TENANT_ID y AZURE_CLIENT_ID con los GUID de la app registrada en Azure AD");
    var decoder =
        NimbusJwtDecoder.withJwkSetUri(
                "https://login.microsoftonline.com/" + tenantId + "/discovery/v2.0/keys")
            .build();
    decoder.setJwtValidator(validator(tenantId, clientId, appIdUri));
    return decoder;
  }

  static OAuth2TokenValidator<Jwt> validator(String tenantId, String clientId, String appIdUri) {
    // Azure emite tokens v1 (sts.windows.net) o v2 (login.microsoftonline.com/.../v2.0)
    // según requestedAccessTokenVersion del manifiesto; ambos usan las mismas claves.
    var issuers =
        Set.of(
            "https://login.microsoftonline.com/" + tenantId + "/v2.0",
            "https://sts.windows.net/" + tenantId + "/");
    // aud: client ID (token v2) o el Application ID URI (token v1, ej. B2C https://x.onmicrosoft.com/...)
    var audiences = new HashSet<>(List.of(clientId, "api://" + clientId));
    if (appIdUri != null && !appIdUri.isBlank()) audiences.add(appIdUri.strip());
    OAuth2TokenValidator<Jwt> issuer =
        jwt ->
            jwt.getIssuer() != null && issuers.contains(jwt.getIssuer().toString())
                ? OAuth2TokenValidatorResult.success()
                : failure("Emisor no corresponde al tenant de Azure AD");
    OAuth2TokenValidator<Jwt> tenant =
        jwt ->
            tenantId.equalsIgnoreCase(jwt.getClaimAsString("tid"))
                ? OAuth2TokenValidatorResult.success()
                : failure("Token de otro tenant");
    OAuth2TokenValidator<Jwt> audience =
        jwt ->
            jwt.getAudience() != null && jwt.getAudience().stream().anyMatch(audiences::contains)
                ? OAuth2TokenValidatorResult.success()
                : failure("El token no fue emitido para esta API (aud)");
    return new DelegatingOAuth2TokenValidator<>(
        new JwtTimestampValidator(), issuer, tenant, audience);
  }

  /** scp (permisos delegados) -> SCOPE_x y roles (app roles) -> ROLE_x. */
  static JwtAuthenticationConverter azureAuthorities() {
    var scopes = new JwtGrantedAuthoritiesConverter();
    scopes.setAuthoritiesClaimName("scp");
    var converter = new JwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(
        jwt -> {
          Collection<GrantedAuthority> all = new ArrayList<>(scopes.convert(jwt));
          var roles = jwt.getClaimAsStringList("roles");
          if (roles != null) roles.forEach(r -> all.add(new SimpleGrantedAuthority("ROLE_" + r)));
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
