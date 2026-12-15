package cl.duoc.bff;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

public final class Api {
  private Api() {}

  public record NuevaCompra(@NotNull UUID eventoId, @Min(1) @Max(10) int cantidad) {}

  public record NuevoEvento(
      @NotBlank @Size(max = 100) String nombre,
      @NotNull @Future Instant fecha,
      @Min(1) @Max(1000000) int capacidad,
      @NotNull @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal precio) {}

  public record EventoResumen(String id, String nombre, Instant fecha) {}

  /** Resumen que recibe el cliente: evento, número de entradas, precio unitario y total. */
  public record Resumen(
      String compraId,
      String estado,
      EventoResumen evento,
      int cantidad,
      BigDecimal precioUnitario,
      BigDecimal total,
      List<String> ticketIds,
      String motivo,
      Instant creadaEn,
      Instant procesadaEn) {

    static Resumen de(Compra c) {
      return new Resumen(
          c.id,
          c.estado.name(),
          new EventoResumen(c.eventoId, c.eventoNombre, c.eventoFecha),
          c.cantidad,
          c.precioUnitario,
          c.total,
          c.ticketIds == null || c.ticketIds.isBlank()
              ? List.of()
              : List.of(c.ticketIds.split(",")),
          c.motivo,
          c.creadaEn,
          c.procesadaEn);
    }
  }

  /** Resultado de consumir la cola de compras. */
  public record Procesamiento(
      int leidas, int confirmadas, int rechazadas, int duplicadas, long pendientes) {}

  public record EstadoColas(String cola, long pendientes, String errores, long conError) {}

  public record Usuario(
      String id, String nombre, String email, List<String> roles, List<String> permisos) {}
}
