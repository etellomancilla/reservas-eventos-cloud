package cl.duoc.bff;

import java.time.Instant;
import java.util.Map;
import org.springframework.amqp.AmqpException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class Errors {
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<?> status(ResponseStatusException e) {
    return response(e.getStatusCode().value(), e.getReason() == null ? "Solicitud inválida" : e.getReason());
  }

  @ExceptionHandler(org.springframework.web.bind.MethodArgumentNotValidException.class)
  ResponseEntity<?> validation(org.springframework.web.bind.MethodArgumentNotValidException e) {
    var campos =
        e.getBindingResult().getFieldErrors().stream()
            .map(f -> f.getField() + ": " + f.getDefaultMessage())
            .sorted()
            .toList();
    return response(400, "Datos inválidos: " + String.join("; ", campos));
  }

  @ExceptionHandler({
    MethodArgumentTypeMismatchException.class,
    org.springframework.http.converter.HttpMessageNotReadableException.class,
    org.springframework.web.bind.MissingServletRequestParameterException.class
  })
  ResponseEntity<?> invalid(Exception e) {
    return response(400, "Formato o valor inválido en la solicitud");
  }

  @ExceptionHandler(AmqpException.class)
  ResponseEntity<?> rabbit(AmqpException e) {
    org.slf4j.LoggerFactory.getLogger(getClass()).warn("RabbitMQ no disponible", e);
    return response(503, "RabbitMQ no disponible; reintenta en unos segundos");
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
