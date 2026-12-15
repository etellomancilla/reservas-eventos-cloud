package cl.duoc.bff;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.GetResponse;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.zip.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Orquesta la compra de entradas:
 *
 * <ol>
 *   <li>{@link #crear}: valida el evento y los cupos, guarda la compra EN_COLA en Oracle y la
 *       publica en compras.pendientes (productor).
 *   <li>{@link #procesar}: consume compras.pendientes; por cada compra crea N reservas pagadas en
 *       ms-reservas y N entradas PDF en ms-tickets (S3). Si algo falla revierte lo creado, marca la
 *       compra RECHAZADA y la rechaza para que RabbitMQ la mueva a compras.errores (consumidor).
 * </ol>
 */
@Service
public class CompraService {
  private static final Logger log = LoggerFactory.getLogger(CompraService.class);

  private final CompraRepository compras;
  private final BackendClient backend;
  private final RabbitTemplate rabbit;
  private final ObjectMapper json;

  public CompraService(
      CompraRepository compras, BackendClient backend, RabbitTemplate rabbit, ObjectMapper json) {
    this.compras = compras;
    this.backend = backend;
    this.rabbit = rabbit;
    this.json = json;
  }

  // ---------- Usuario del token B2C ----------

  static String usuarioId(Jwt jwt) {
    String id = Optional.ofNullable(jwt.getClaimAsString("oid")).orElse(jwt.getSubject());
    if (id == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Token sin oid ni sub");
    id = id.replaceAll("[^A-Za-z0-9_-]", "");
    return id.length() > 60 ? id.substring(0, 60) : id;
  }

  static String email(Jwt jwt) {
    var emails = jwt.getClaimAsStringList("emails");
    if (emails != null && !emails.isEmpty()) return emails.get(0);
    return jwt.getClaimAsString("email");
  }

  static String nombre(Jwt jwt) {
    var n = jwt.getClaimAsString("name");
    if (n == null || n.isBlank() || "unknown".equalsIgnoreCase(n)) n = email(jwt);
    if (n == null || n.isBlank()) n = "Cliente";
    n = n.strip();
    return n.length() > 100 ? n.substring(0, 100) : n;
  }

  // ---------- Productor ----------

  public Api.Resumen crear(Jwt jwt, Api.NuevaCompra body) {
    var evento = backend.evento(body.eventoId());
    if (evento.fecha() == null || !evento.fecha().isAfter(Instant.now()))
      throw new ResponseStatusException(HttpStatus.CONFLICT, "El evento ya ocurrió");
    if (evento.disponibles() < body.cantidad())
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Solo quedan " + evento.disponibles() + " entradas para este evento");

    var c = new Compra();
    c.id = UUID.randomUUID().toString();
    c.usuarioId = usuarioId(jwt);
    c.usuarioNombre = nombre(jwt);
    c.usuarioEmail = email(jwt);
    c.eventoId = evento.id().toString();
    c.eventoNombre = evento.nombre();
    c.eventoFecha = evento.fecha();
    c.cantidad = body.cantidad();
    c.precioUnitario = evento.precio();
    c.total = evento.precio().multiply(BigDecimal.valueOf(body.cantidad()));
    c.estado = Compra.Estado.EN_COLA;
    c.creadaEn = Instant.now();
    compras.save(c);

    var mensaje =
        new CompraMensaje(
            c.id, c.usuarioId, c.usuarioNombre, evento.id(), c.cantidad, c.precioUnitario, c.total,
            c.creadaEn);
    try {
      rabbit.convertAndSend(
          ColasConfig.EXCHANGE,
          ColasConfig.RK_NUEVA,
          mensaje,
          m -> {
            m.getMessageProperties().setMessageId(c.id);
            m.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            return m;
          });
    } catch (AmqpException e) {
      c.estado = Compra.Estado.RECHAZADA;
      c.motivo = "RabbitMQ no disponible al registrar la compra";
      c.procesadaEn = Instant.now();
      compras.save(c);
      throw e;
    }
    log.info("Compra {} publicada en {} ({} entradas)", c.id, ColasConfig.COLA, c.cantidad);
    return Api.Resumen.de(c);
  }

  // ---------- Consumidor ----------

  public Api.Procesamiento procesar(int max) {
    int limite = Math.max(1, Math.min(max, 50));
    return rabbit.execute(
        channel -> {
          int leidas = 0, confirmadas = 0, rechazadas = 0, duplicadas = 0;
          GetResponse r;
          while (leidas < limite && (r = channel.basicGet(ColasConfig.COLA, false)) != null) {
            leidas++;
            long tag = r.getEnvelope().getDeliveryTag();
            switch (procesarMensaje(r.getBody())) {
              case CONFIRMADA -> {
                confirmadas++;
                channel.basicAck(tag, false);
              }
              case DUPLICADA -> {
                duplicadas++;
                channel.basicAck(tag, false);
              }
              case RECHAZADA -> {
                rechazadas++;
                channel.basicNack(tag, false, false); // dead-letter -> compras.errores
              }
            }
          }
          return new Api.Procesamiento(
              leidas, confirmadas, rechazadas, duplicadas, channel.messageCount(ColasConfig.COLA));
        });
  }

  enum Resultado {
    CONFIRMADA,
    RECHAZADA,
    DUPLICADA
  }

  Resultado procesarMensaje(byte[] body) {
    CompraMensaje m;
    try {
      m = json.readValue(body, CompraMensaje.class);
    } catch (Exception e) {
      log.warn("Mensaje ilegible en {}; se envía a {}", ColasConfig.COLA, ColasConfig.ERRORES);
      return Resultado.RECHAZADA;
    }
    var compra = m.compraId() == null ? null : compras.findById(m.compraId()).orElse(null);
    if (compra == null) {
      log.warn("Compra {} no existe en Oracle; se envía a {}", m.compraId(), ColasConfig.ERRORES);
      return Resultado.RECHAZADA;
    }
    if (compra.estado != Compra.Estado.EN_COLA) return Resultado.DUPLICADA;

    var reservas = new ArrayList<UUID>();
    var tickets = new ArrayList<UUID>();
    try {
      for (int i = 1; i <= compra.cantidad; i++) {
        var reserva = backend.reservarPagada(UUID.fromString(compra.eventoId), compra.usuarioId);
        reservas.add(reserva.id());
        var ticket =
            backend.crearTicket(
                reserva.id(), compra.usuarioNombre, "General " + i + "/" + compra.cantidad);
        tickets.add(ticket.id());
      }
      compra.estado = Compra.Estado.CONFIRMADA;
      compra.ticketIds = String.join(",", tickets.stream().map(UUID::toString).toList());
      compra.procesadaEn = Instant.now();
      compras.save(compra);
      log.info("Compra {} confirmada con {} entradas", compra.id, tickets.size());
      return Resultado.CONFIRMADA;
    } catch (RuntimeException e) {
      revertir(reservas, tickets);
      compra.estado = Compra.Estado.RECHAZADA;
      compra.motivo = motivo(e);
      compra.procesadaEn = Instant.now();
      compras.save(compra);
      log.warn("Compra {} rechazada: {}", compra.id, compra.motivo);
      return Resultado.RECHAZADA;
    }
  }

  private void revertir(List<UUID> reservas, List<UUID> tickets) {
    for (var t : tickets)
      try {
        backend.eliminarTicket(t);
      } catch (RuntimeException e) {
        log.warn("No se pudo eliminar el ticket {} al revertir", t);
      }
    for (var r : reservas)
      try {
        backend.cancelarReserva(r);
      } catch (RuntimeException e) {
        log.warn("No se pudo cancelar la reserva {} al revertir", r);
      }
  }

  private static String motivo(RuntimeException e) {
    String m = e instanceof ResponseStatusException rse ? rse.getReason() : e.getMessage();
    if (m == null || m.isBlank()) m = e.getClass().getSimpleName();
    return m.length() > 500 ? m.substring(0, 500) : m;
  }

  public Api.EstadoColas colas() {
    return rabbit.execute(
        ch ->
            new Api.EstadoColas(
                ColasConfig.COLA,
                ch.messageCount(ColasConfig.COLA),
                ColasConfig.ERRORES,
                ch.messageCount(ColasConfig.ERRORES)));
  }

  // ---------- Consultas del cliente ----------

  public List<Api.Resumen> listar(Jwt jwt, boolean todas, boolean admin) {
    var page = PageRequest.of(0, 50);
    var lista =
        todas && admin
            ? compras.findAllByOrderByCreadaEnDesc(page)
            : compras.findByUsuarioIdOrderByCreadaEnDesc(usuarioId(jwt), page);
    return lista.stream().map(Api.Resumen::de).toList();
  }

  public Compra compra(Jwt jwt, String id, boolean admin) {
    var c =
        compras
            .findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Compra inexistente"));
    if (!admin && !c.usuarioId.equals(usuarioId(jwt)))
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Compra inexistente");
    return c;
  }

  /** ZIP con un PDF por entrada, descargados de S3 a través de ms-tickets. */
  public byte[] entradas(Jwt jwt, String id, boolean admin) {
    var c = compra(jwt, id, admin);
    if (c.estado != Compra.Estado.CONFIRMADA)
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "La compra está " + c.estado + "; las entradas se generan al confirmarla");
    var out = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(out)) {
      int i = 1;
      for (var t : c.ticketIds.split(",")) {
        zip.putNextEntry(new ZipEntry("entrada-" + i++ + "-" + t + ".pdf"));
        zip.write(backend.pdf(UUID.fromString(t)));
        zip.closeEntry();
      }
    } catch (java.io.IOException e) {
      throw new IllegalStateException("No se pudo armar el ZIP", e);
    }
    return out.toByteArray();
  }
}
