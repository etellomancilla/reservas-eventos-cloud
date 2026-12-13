package cl.duoc.tickets;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Mensaje JSON que viaja por las colas. resultado = OK (cola 1) o ERROR (cola 2). */
public record TicketMensaje(
    UUID mensajeId,
    String operacion,
    String resultado,
    UUID ticketId,
    UUID reservaId,
    UUID eventoId,
    String usuarioId,
    String titular,
    String asiento,
    BigDecimal precio,
    String s3Key,
    String estadoArchivo,
    String error,
    Instant fecha) {

  static TicketMensaje de(String operacion, String resultado, Ticket t, String error) {
    return new TicketMensaje(
        UUID.randomUUID(),
        operacion,
        resultado,
        t.id,
        t.reservaId,
        t.eventoId,
        t.usuarioId,
        t.titular,
        t.asiento,
        t.precio,
        t.s3Key,
        t.estadoArchivo == null ? null : t.estadoArchivo.name(),
        error,
        Instant.now());
  }

  TicketMensaje comoError(String motivo) {
    return new TicketMensaje(
        mensajeId, operacion, "ERROR", ticketId, reservaId, eventoId, usuarioId, titular, asiento,
        precio, s3Key, estadoArchivo, motivo, fecha);
  }
}
