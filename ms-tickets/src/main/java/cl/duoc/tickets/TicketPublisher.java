package cl.duoc.tickets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Productor: el único componente que transmite mensajes a ambas colas. Cada operación de ticket
 * exitosa va a la cola 1; si la operación falla, o si la cola 1 no acepta el mensaje, el ticket se
 * envía a la cola 2 de errores. Un problema con RabbitMQ nunca cambia la respuesta HTTP.
 */
@Component
public class TicketPublisher {
  private static final Logger log = LoggerFactory.getLogger(TicketPublisher.class);
  private final RabbitTemplate rabbit;

  public TicketPublisher(RabbitTemplate rabbit) {
    this.rabbit = rabbit;
  }

  public void exito(String operacion, Ticket t) {
    var mensaje = TicketMensaje.de(operacion, "OK", t, null);
    try {
      rabbit.convertAndSend(ColasConfig.EXCHANGE, ColasConfig.RK_OK, mensaje);
    } catch (AmqpException e) {
      log.warn("Cola 1 no disponible; el ticket {} se envía a la cola 2", t.id, e);
      enviarError(mensaje.comoError("No se pudo publicar en la cola 1: " + e.getMessage()));
    }
  }

  public void fallo(String operacion, Ticket t, Exception causa) {
    fallo(operacion, t, motivo(causa));
  }

  public void fallo(String operacion, Ticket t, String motivo) {
    enviarError(TicketMensaje.de(operacion, "ERROR", t, motivo));
  }

  private void enviarError(TicketMensaje mensaje) {
    try {
      rabbit.convertAndSend(ColasConfig.EXCHANGE, ColasConfig.RK_ERROR, mensaje);
    } catch (AmqpException e) {
      log.error("Tampoco se pudo publicar en la cola 2 el mensaje {}", mensaje, e);
    }
  }

  static String motivo(Exception e) {
    if (e instanceof ResponseStatusException r)
      return r.getStatusCode().value() + " " + (r.getReason() == null ? "" : r.getReason());
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }
}
