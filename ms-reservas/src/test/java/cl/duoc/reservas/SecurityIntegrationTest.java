package cl.duoc.reservas;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:reservassec;DB_CLOSE_DELAY=-1",
      "azure.tenant-id=" + SecurityIntegrationTest.TENANT,
      "azure.client-id=" + SecurityIntegrationTest.CLIENT,
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=create-drop"
    })
@AutoConfigureMockMvc
class SecurityIntegrationTest {
  static final String TENANT = "11111111-1111-1111-1111-111111111111";
  static final String CLIENT = "22222222-2222-2222-2222-222222222222";

  @Autowired MockMvc mvc;

  @Test
  void healthIsPublicForDeploymentChecks() throws Exception {
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
  }

  @Test
  void rejectsRequestsWithoutToken() throws Exception {
    mvc.perform(get("/api/eventos/00000000-0000-0000-0000-000000000000"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Bearer")))
        .andExpect(jsonPath("$.status").value(401));
  }

  @Test
  void rejectsMalformedToken() throws Exception {
    mvc.perform(get("/api/eventos/00000000-0000-0000-0000-000000000000").header("Authorization", "Bearer no-es-un-jwt"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void acceptsGestionRole() throws Exception {
    mvc.perform(get("/api/eventos/00000000-0000-0000-0000-000000000000").with(jwt().authorities(new SimpleGrantedAuthority("ROLE_Tickets.Gestion"))))
        .andExpect(status().isNotFound());
  }

  @Test
  void rejectsTokensWithoutGestionRole() throws Exception {
    mvc.perform(get("/api/eventos/00000000-0000-0000-0000-000000000000").with(jwt().authorities(new SimpleGrantedAuthority("ROLE_Tickets.Descarga"))))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.status").value(403));
    mvc.perform(get("/api/eventos/00000000-0000-0000-0000-000000000000").with(jwt()))
        .andExpect(status().isForbidden());
  }

  @Test
  void validatesAzureIssuerTenantAndAudience() {
    var validator = SecurityConfig.validator(TENANT, CLIENT, "https://demo.onmicrosoft.com/" + CLIENT);
    String v2 = "https://login.microsoftonline.com/" + TENANT + "/v2.0";
    String v1 = "https://sts.windows.net/" + TENANT + "/";
    assertThat(validator.validate(token(v2, TENANT, CLIENT)).hasErrors()).isFalse();
    assertThat(validator.validate(token(v1, TENANT, "api://" + CLIENT)).hasErrors()).isFalse();
    assertThat(validator.validate(token(v1, TENANT, "https://demo.onmicrosoft.com/" + CLIENT)).hasErrors())
        .isFalse();
    assertThat(validator.validate(token(v2, TENANT, "otra-api")).hasErrors()).isTrue();
    assertThat(validator.validate(token("https://evil.example/v2.0", TENANT, CLIENT)).hasErrors())
        .isTrue();
    String other = "33333333-3333-3333-3333-333333333333";
    assertThat(validator.validate(token(v2, other, CLIENT)).hasErrors()).isTrue();
  }

  @Test
  void mapsAzureRolesAndScopes() {
    var jwt =
        Jwt.withTokenValue("t")
            .header("alg", "RS256")
            .claim("roles", List.of("Tickets.Gestion"))
            .claim("scp", "tickets.access")
            .build();
    assertThat(SecurityConfig.azureAuthorities().convert(jwt).getAuthorities())
        .contains(
            new SimpleGrantedAuthority("ROLE_Tickets.Gestion"),
            new SimpleGrantedAuthority("SCOPE_tickets.access"));
  }

  static Jwt token(String issuer, String tenant, String audience) {
    return Jwt.withTokenValue("t")
        .header("alg", "RS256")
        .issuer(issuer)
        .audience(List.of(audience))
        .claim("tid", tenant)
        .issuedAt(Instant.now().minusSeconds(60))
        .expiresAt(Instant.now().plusSeconds(3600))
        .build();
  }
}
