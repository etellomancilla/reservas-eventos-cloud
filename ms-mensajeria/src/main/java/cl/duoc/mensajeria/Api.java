package cl.duoc.mensajeria;

import java.util.List;
import java.util.Map;

public final class Api {
  private Api() {}

  /** Resultado de consumir la cola 1. */
  public record Procesamiento(
      int leidos, int guardados, int duplicados, int enviadosACola2, long pendientesCola1) {}

  public record EstadoColas(String cola1, long mensajesCola1, String cola2, long mensajesCola2) {}

  /** Mensaje de la cola 2 leído sin quitarlo de la cola. */
  public record MensajeError(Map<String, Object> mensaje, String origen) {}

  public record Errores(long total, List<MensajeError> mensajes) {}
}
