package cl.duoc.tickets;

import static org.assertj.core.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** ms-tickets debe reenviar a ms-reservas el mismo JWT recibido. */
class TokenRelayTest {
  HttpServer server;
  final AtomicReference<String> authorization = new AtomicReference<>();

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/reservas/",
        exchange -> {
          authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] body =
              ("{\"id\":\"" + UUID.randomUUID() + "\",\"estado\":\"PAGADA\"}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
    SecurityContextHolder.clearContext();
  }

  @Test
  void forwardsIncomingBearerToken() {
    var jwt = Jwt.withTokenValue("token-azure").header("alg", "RS256").subject("x").build();
    SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    var client = new ReservasClient("http://127.0.0.1:" + server.getAddress().getPort());
    client.reserva(UUID.randomUUID());
    assertThat(authorization.get()).isEqualTo("Bearer token-azure");
  }
}
