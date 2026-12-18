package cl.duoc.bff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Llamadas HTTP reales: el rollback de una compra cancela reservas con PATCH. */
class BackendClientTest {

  @Test
  void cancelarReservaEnviaPatchConTokenDeServicio() throws Exception {
    var metodo = new AtomicReference<String>();
    var ruta = new AtomicReference<String>();
    var auth = new AtomicReference<String>();
    var cuerpo = new AtomicReference<String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          metodo.set(ex.getRequestMethod());
          ruta.set(ex.getRequestURI().getPath());
          auth.set(ex.getRequestHeaders().getFirst("Authorization"));
          cuerpo.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          var res = "{}".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(200, res.length);
          ex.getResponseBody().write(res);
          ex.close();
        });
    server.start();
    try {
      var token = mock(ServiceToken.class);
      when(token.get()).thenReturn("tok");
      var url = "http://127.0.0.1:" + server.getAddress().getPort();
      var id = UUID.randomUUID();

      new BackendClient(token, url, url).cancelarReserva(id);

      assertThat(metodo.get()).isEqualTo("PATCH");
      assertThat(ruta.get()).isEqualTo("/api/reservas/" + id + "/estado");
      assertThat(auth.get()).isEqualTo("Bearer tok");
      assertThat(cuerpo.get()).contains("\"estado\":\"CANCELADA\"");
    } finally {
      server.stop(0);
    }
  }
}
