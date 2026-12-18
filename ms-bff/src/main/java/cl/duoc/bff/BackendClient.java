package cl.duoc.bff;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Llamadas del BFF a ms-reservas y ms-tickets. Usa el token de servicio del BFF (App Roles de
 * Azure AD), no el token del usuario final.
 */
@Component
public class BackendClient {
  public record Evento(
      UUID id, String nombre, Instant fecha, BigDecimal precio, int capacidad, long disponibles) {}

  public record EventoCreado(UUID id, String nombre, Instant fecha, int capacidad, BigDecimal precio) {}

  public record Estadisticas(UUID eventoId, long reservasActivas) {}

  public record Reserva(UUID id, UUID eventoId, String usuarioId, String estado) {}

  public record Ticket(UUID id, UUID reservaId, String asiento, String estadoArchivo, String s3Key) {}

  private final RestClient reservas, tickets;

  public BackendClient(
      ServiceToken token,
      @Value("${reservas.url}") String reservasUrl,
      @Value("${tickets.url}") String ticketsUrl) {
    reservas = client(reservasUrl, token);
    tickets = client(ticketsUrl, token);
  }

  private static RestClient client(String url, ServiceToken token) {
    // HttpClient del JDK: soporta PATCH (HttpURLConnection no), necesario para cancelar reservas.
    var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    var factory = new JdkClientHttpRequestFactory(http);
    factory.setReadTimeout(Duration.ofSeconds(20)); // ms-tickets genera y sube el PDF a S3
    return RestClient.builder()
        .baseUrl(url)
        .requestFactory(factory)
        .requestInterceptor(
            (request, body, execution) -> {
              request.getHeaders().setBearerAuth(token.get());
              return execution.execute(request, body);
            })
        .build();
  }

  public List<Evento> eventos() {
    return call("ms-reservas", () -> reservas.get().uri("/api/eventos").retrieve().body(Evento[].class))
        .map(List::of)
        .orElse(List.of());
  }

  /** Evento con cupos disponibles = capacidad - reservas activas. */
  public Evento evento(UUID id) {
    var e =
        call("ms-reservas", () -> reservas.get().uri("/api/eventos/{id}", id).retrieve().body(EventoCreado.class))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Evento inexistente"));
    var est =
        call("ms-reservas", () -> reservas.get().uri("/api/eventos/{id}/estadisticas", id).retrieve().body(Estadisticas.class))
            .orElseThrow();
    return new Evento(
        e.id(), e.nombre(), e.fecha(), e.precio(), e.capacidad(),
        Math.max(0, e.capacidad() - est.reservasActivas()));
  }

  public EventoCreado crearEvento(Api.NuevoEvento body) {
    return call("ms-reservas", () -> reservas.post().uri("/api/eventos").body(body).retrieve().body(EventoCreado.class))
        .orElseThrow();
  }

  public Reserva reservarPagada(UUID eventoId, String usuarioId) {
    var body = Map.of("eventoId", eventoId, "usuarioId", usuarioId, "estado", "PAGADA");
    return call("ms-reservas", () -> reservas.post().uri("/api/reservas").body(body).retrieve().body(Reserva.class))
        .orElseThrow();
  }

  public void cancelarReserva(UUID id) {
    call("ms-reservas", () -> reservas.patch().uri("/api/reservas/{id}/estado", id)
        .body(Map.of("estado", "CANCELADA")).retrieve().toBodilessEntity());
  }

  /** ms-tickets genera el PDF de la entrada y lo sube a S3. */
  public Ticket crearTicket(UUID reservaId, String titular, String asiento) {
    var body = Map.of("reservaId", reservaId, "titular", titular, "asiento", asiento);
    return call("ms-tickets", () -> tickets.post().uri("/api/tickets").body(body).retrieve().body(Ticket.class))
        .orElseThrow();
  }

  public void eliminarTicket(UUID id) {
    call("ms-tickets", () -> tickets.delete().uri("/api/tickets/{id}", id).retrieve().toBodilessEntity());
  }

  public byte[] pdf(UUID ticketId) {
    return call("ms-tickets", () -> tickets.get().uri("/api/tickets/{id}/archivo", ticketId).retrieve().body(byte[].class))
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_GATEWAY, "PDF vacío"));
  }

  interface Call<T> {
    T run();
  }

  private static <T> Optional<T> call(String servicio, Call<T> call) {
    try {
      return Optional.ofNullable(call.run());
    } catch (HttpClientErrorException.NotFound ex) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, servicio + ": recurso inexistente");
    } catch (HttpClientErrorException.Conflict ex) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, servicio + ": " + mensaje(ex));
    } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden ex) {
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, servicio + " rechazó el token de servicio del BFF (revisa los App Roles de bff-servicio)");
    } catch (HttpClientErrorException ex) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, servicio + ": " + mensaje(ex));
    } catch (RestClientException | IllegalStateException ex) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "No se pudo contactar " + servicio);
    }
  }

  private static String mensaje(HttpClientErrorException ex) {
    var m = ex.getResponseBodyAs(Map.class);
    return m != null && m.get("message") != null ? m.get("message").toString() : ex.getStatusText();
  }
}
