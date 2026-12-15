package cl.duoc.bff;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;

/** Tabla COMPRAS en Oracle Cloud (script en db/oracle/02_compras.sql). */
@Entity
@Table(
    name = "COMPRAS",
    indexes = {
      @Index(name = "IDX_COMPRAS_USUARIO", columnList = "usuarioId,creadaEn"),
      @Index(name = "IDX_COMPRAS_ESTADO", columnList = "estado")
    })
public class Compra {
  public enum Estado {
    EN_COLA,
    CONFIRMADA,
    RECHAZADA
  }

  @Id
  @Column(length = 36)
  public String id;

  @Column(nullable = false, length = 60)
  public String usuarioId;

  @Column(length = 100)
  public String usuarioNombre;

  @Column(length = 200)
  public String usuarioEmail;

  @Column(nullable = false, length = 36)
  public String eventoId;

  @Column(nullable = false, length = 100)
  public String eventoNombre;

  public Instant eventoFecha;

  @Column(nullable = false)
  public int cantidad;

  @Column(nullable = false, precision = 14, scale = 2)
  public BigDecimal precioUnitario;

  @Column(nullable = false, precision = 14, scale = 2)
  public BigDecimal total;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  public Estado estado;

  @Column(length = 500)
  public String motivo;

  /** IDs de los tickets (uno por entrada) separados por coma. */
  @Column(length = 1000)
  public String ticketIds;

  @Column(nullable = false)
  public Instant creadaEn;

  public Instant procesadaEn;

  public Compra() {}
}
