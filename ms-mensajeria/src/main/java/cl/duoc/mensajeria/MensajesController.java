package cl.duoc.mensajeria;

import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/mensajes")
public class MensajesController {
  private final ConsumidorService consumidor;
  private final TicketColaRepository repo;

  public MensajesController(ConsumidorService consumidor, TicketColaRepository repo) {
    this.consumidor = consumidor;
    this.repo = repo;
  }

  /** Consume los mensajes de la cola 1 y los guarda en Oracle Cloud. */
  @PostMapping("/procesar")
  public Api.Procesamiento procesar(@RequestParam(defaultValue = "50") int max) {
    return consumidor.procesar(limite(max));
  }

  /** Tickets guardados en la tabla TICKETS_COLA de Oracle (más recientes primero). */
  @GetMapping
  public List<TicketCola> guardados(
      @RequestParam(required = false) String eventoId,
      @RequestParam(required = false) String ticketId,
      @RequestParam(defaultValue = "50") int max) {
    var page = PageRequest.of(0, limite(max));
    if (ticketId != null) return repo.findByTicketIdOrderByGuardadoEnDesc(ticketId, page);
    if (eventoId != null) return repo.findByEventoIdOrderByGuardadoEnDesc(eventoId, page);
    return repo.findAllByOrderByGuardadoEnDesc(page);
  }

  /** Cantidad de mensajes en la cola 1 y en la cola 2. */
  @GetMapping("/colas")
  public Api.EstadoColas colas() {
    return consumidor.estado();
  }

  /** Mensajes con error de la cola 2, sin quitarlos de la cola. */
  @GetMapping("/errores")
  public Api.Errores errores(@RequestParam(defaultValue = "20") int max) {
    return consumidor.errores(limite(max));
  }

  private static int limite(int max) {
    if (max < 1 || max > 200)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "max debe estar entre 1 y 200");
    return max;
  }
}
