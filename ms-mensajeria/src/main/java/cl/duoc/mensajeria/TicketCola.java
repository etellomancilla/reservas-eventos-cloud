package cl.duoc.mensajeria;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * Tabla TICKETS_COLA en Oracle Cloud: distinta de las tablas de las evaluaciones anteriores
 * (evento, reserva, ticket). Guarda cada mensaje consumido desde la cola 1.
 */
@Entity
@Table(
    name = "TICKETS_COLA",
    indexes = {
      @Index(name = "IDX_TICKETS_COLA_TICKET", columnList = "ticketId"),
      @Index(name = "IDX_TICKETS_COLA_EVENTO", columnList = "eventoId")
    })
public class TicketCola {
  @Id
  @Column(length = 36)
  public String mensajeId;

  @Column(nullable = false, length = 20)
  public String operacion;

  @Column(nullable = false, length = 36)
  public String ticketId;

  @Column(length = 36)
  public String reservaId;

  @Column(length = 36)
  public String eventoId;

  @Column(length = 60)
  public String usuarioId;

  @Column(length = 100)
  public String titular;

  @Column(length = 30)
  public String asiento;

  @Column(precision = 14, scale = 2)
  public BigDecimal precio;

  @Column(length = 300)
  public String s3Key;

  @Column(length = 20)
  public String estadoArchivo;

  public Instant fechaOperacion;

  @Column(nullable = false)
  public Instant guardadoEn;

  public TicketCola() {}

  static TicketCola de(TicketMensaje m) {
    var t = new TicketCola();
    t.mensajeId = m.mensajeId().toString();
    t.operacion = m.operacion();
    t.ticketId = m.ticketId().toString();
    t.reservaId = m.reservaId() == null ? null : m.reservaId().toString();
    t.eventoId = m.eventoId() == null ? null : m.eventoId().toString();
    t.usuarioId = m.usuarioId();
    t.titular = m.titular();
    t.asiento = m.asiento();
    t.precio = m.precio();
    t.s3Key = m.s3Key();
    t.estadoArchivo = m.estadoArchivo();
    t.fechaOperacion = m.fecha();
    t.guardadoEn = Instant.now();
    return t;
  }
}
