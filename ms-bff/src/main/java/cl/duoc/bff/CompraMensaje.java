package cl.duoc.bff;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Mensaje de la cola compras.pendientes. */
public record CompraMensaje(
    String compraId,
    String usuarioId,
    String titular,
    UUID eventoId,
    int cantidad,
    BigDecimal precioUnitario,
    BigDecimal total,
    Instant fecha) {}
