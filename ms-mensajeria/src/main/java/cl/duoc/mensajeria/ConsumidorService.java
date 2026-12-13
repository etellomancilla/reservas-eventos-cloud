package cl.duoc.mensajeria;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.GetResponse;
import java.io.IOException;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

/**
 * Consumidor: lee la cola 1 bajo demanda (cuando se llama al endpoint) y guarda cada ticket en la
 * tabla TICKETS_COLA de Oracle Cloud. Un mensaje que no se puede guardar se rechaza sin reencolar y
 * RabbitMQ lo mueve a la cola 2 por el dead-letter exchange.
 */
@Service
public class ConsumidorService {
  private static final Logger log = LoggerFactory.getLogger(ConsumidorService.class);
  private final RabbitTemplate rabbit;
  private final TicketColaRepository repo;
  private final ObjectMapper json;

  public ConsumidorService(RabbitTemplate rabbit, TicketColaRepository repo, ObjectMapper json) {
    this.rabbit = rabbit;
    this.repo = repo;
    this.json = json;
  }

  public synchronized Api.Procesamiento procesar(int max) {
    return rabbit.execute(
        ch -> {
          int leidos = 0, guardados = 0, duplicados = 0, rechazados = 0;
          while (leidos < max) {
            GetResponse r = ch.basicGet(ColasConfig.COLA1, false);
            if (r == null) break;
            leidos++;
            long tag = r.getEnvelope().getDeliveryTag();
            try {
              TicketMensaje m = validar(json.readValue(r.getBody(), TicketMensaje.class));
              if (repo.existsById(m.mensajeId().toString())) duplicados++;
              else {
                repo.save(TicketCola.de(m));
                guardados++;
              }
              ch.basicAck(tag, false);
            } catch (Exception e) {
              log.warn("Mensaje rechazado desde la cola 1; RabbitMQ lo envía a la cola 2", e);
              ch.basicNack(tag, false, false);
              rechazados++;
            }
          }
          return new Api.Procesamiento(
              leidos, guardados, duplicados, rechazados, ch.messageCount(ColasConfig.COLA1));
        });
  }

  static TicketMensaje validar(TicketMensaje m) {
    if (m.mensajeId() == null || m.ticketId() == null || m.operacion() == null)
      throw new IllegalArgumentException("Mensaje sin mensajeId, ticketId u operacion");
    if (!"OK".equals(m.resultado()))
      throw new IllegalArgumentException("La cola 1 solo admite tickets con resultado OK");
    return m;
  }

  public Api.EstadoColas estado() {
    return rabbit.execute(
        ch ->
            new Api.EstadoColas(
                ColasConfig.COLA1,
                ch.messageCount(ColasConfig.COLA1),
                ColasConfig.COLA2,
                ch.messageCount(ColasConfig.COLA2)));
  }

  /** Muestra los mensajes de la cola 2 sin consumirlos (se devuelven a la cola al terminar). */
  public Api.Errores errores(int max) {
    return rabbit.execute(
        ch -> {
          var mensajes = new ArrayList<Api.MensajeError>();
          long ultimo = -1;
          try {
            while (mensajes.size() < max) {
              GetResponse r = ch.basicGet(ColasConfig.COLA2, false);
              if (r == null) break;
              ultimo = r.getEnvelope().getDeliveryTag();
              mensajes.add(new Api.MensajeError(leer(r.getBody()), origen(r)));
            }
          } finally {
            if (ultimo >= 0) ch.basicNack(ultimo, true, true);
          }
          return new Api.Errores(ch.messageCount(ColasConfig.COLA2), mensajes);
        });
  }

  private Map<String, Object> leer(byte[] body) {
    try {
      return json.readValue(body, new TypeReference<>() {});
    } catch (IOException e) {
      return Map.of("contenido", new String(body, java.nio.charset.StandardCharsets.UTF_8));
    }
  }

  /** Publicado directo por ms-tickets o rechazado por este consumidor (dead-letter). */
  static String origen(GetResponse r) {
    var headers = r.getProps() == null ? null : r.getProps().getHeaders();
    return headers != null && headers.containsKey("x-death")
        ? "Rechazado por el consumidor de la cola 1 (dead-letter)"
        : "Publicado por ms-tickets: la operación del ticket falló";
  }
}
