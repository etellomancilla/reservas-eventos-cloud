package cl.duoc.tickets;

import java.time.Instant;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class Errors {
  private final TicketPublisher colas;

  public Errors(TicketPublisher colas) {
    this.colas = colas;
  }

  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<?> status(ResponseStatusException e) {
    return response(
        e.getStatusCode().value(), e.getReason() == null ? "Solicitud inválida" : e.getReason());
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<?> validation(MethodArgumentNotValidException e) {
    String message =
        e.getBindingResult().getFieldErrors().stream()
            .map(f -> f.getField() + ": " + f.getDefaultMessage())
            .collect(java.util.stream.Collectors.joining("; "));
    // Un ticket con datos inválidos también es un ticket fallido: va a la cola 2.
    if (e.getBindingResult().getTarget() instanceof Api.NuevoTicket n)
      colas.fallo(
          "GENERAR",
          TicketsService.borrador(null, n.reservaId(), n.titular(), n.asiento()),
          "400 " + message);
    else if (e.getBindingResult().getTarget() instanceof Api.EditarTicket m)
      colas.fallo(
          "MODIFICAR", TicketsService.borrador(null, null, m.titular(), m.asiento()), "400 " + message);
    return response(400, message);
  }

  @ExceptionHandler({
    MethodArgumentTypeMismatchException.class,
    HttpMessageNotReadableException.class,
    IllegalArgumentException.class
  })
  ResponseEntity<?> invalid(Exception e) {
    return response(400, "Formato o valor inválido en la solicitud");
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  ResponseEntity<?> conflict(Exception e) {
    return response(409, "Conflicto de datos: registro duplicado o referencia inválida");
  }

  @ExceptionHandler(StorageFailure.class)
  ResponseEntity<?> storage(StorageFailure e) {
    org.slf4j.LoggerFactory.getLogger(getClass())
        .warn("Fallo de almacenamiento del ticket {}", e.ticketId, e);
    return ResponseEntity.status(503)
        .body(Map.of("status", 503, "message", e.getMessage(), "ticketId", e.ticketId));
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<?> unexpected(Exception e) {
    org.slf4j.LoggerFactory.getLogger(getClass()).error("Error inesperado", e);
    return response(500, "Error interno; revisa los registros del servicio");
  }

  private ResponseEntity<?> response(int status, String message) {
    return ResponseEntity.status(status)
        .body(Map.of("status", status, "message", message, "timestamp", Instant.now()));
  }
}
