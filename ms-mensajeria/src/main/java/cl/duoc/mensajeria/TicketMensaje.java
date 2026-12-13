package cl.duoc.mensajeria;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Mensaje publicado por ms-tickets (TicketPublisher). */
@JsonIgnoreProperties(ignoreUnknown = true)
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
    Instant fecha) {}
