package cl.duoc.bff;

import java.time.Instant;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * Token de servicio del BFF (OAuth 2.0 client credentials en Azure AD). El BFF atiende a los
 * usuarios con su token de B2C, pero llama a ms-reservas y ms-tickets con su propia identidad
 * (App Roles Tickets.Gestion y Tickets.Descarga).
 */
@Component
public class ServiceToken {
  private final RestClient http = RestClient.create();
  private final String tokenUrl, clientId, clientSecret, scope;
  private String token;
  private Instant expira = Instant.EPOCH;

  public ServiceToken(
      @Value("${b2c.tenant-id}") String tenantId,
      @Value("${bff.client-id}") String clientId,
      @Value("${bff.client-secret}") String clientSecret,
      @Value("${bff.scope-servicios}") String scope) {
    this.tokenUrl = "https://login.microsoftonline.com/" + tenantId + "/oauth2/v2.0/token";
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.scope = scope;
  }

  public synchronized String get() {
    if (token != null && Instant.now().isBefore(expira.minusSeconds(120))) return token;
    var form = new LinkedMultiValueMap<String, String>();
    form.add("grant_type", "client_credentials");
    form.add("client_id", clientId);
    form.add("client_secret", clientSecret);
    form.add("scope", scope);
    Map<?, ?> r =
        http.post()
            .uri(tokenUrl)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(form)
            .retrieve()
            .body(Map.class);
    if (r == null || !(r.get("access_token") instanceof String t))
      throw new IllegalStateException("Azure AD no entregó el token de servicio del BFF");
    token = t;
    long segundos = r.get("expires_in") instanceof Number n ? n.longValue() : 3600;
    expira = Instant.now().plusSeconds(segundos);
    return token;
  }
}
