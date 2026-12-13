package cl.duoc.tickets;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.*;

/**
 * Topología RabbitMQ (la misma declaración existe en ms-mensajeria, así cualquiera puede arrancar
 * primero):
 *
 * <ul>
 *   <li>Cola 1 {@value #COLA1}: tickets procesados correctamente.
 *   <li>Cola 2 {@value #COLA2}: tickets con error. Recibe los fallos que publica ms-tickets y,
 *       mediante dead-letter, los mensajes que el consumidor rechaza desde la cola 1.
 * </ul>
 */
@Configuration
public class ColasConfig {
  public static final String EXCHANGE = "tickets.exchange";
  public static final String DLX = "tickets.dlx";
  public static final String COLA1 = "tickets.cola1";
  public static final String COLA2 = "tickets.cola2.errores";
  public static final String RK_OK = "ticket.ok";
  public static final String RK_ERROR = "ticket.error";

  @Bean
  Declarables colasTickets() {
    var exchange = new DirectExchange(EXCHANGE, true, false);
    var dlx = new DirectExchange(DLX, true, false);
    var cola1 =
        QueueBuilder.durable(COLA1).deadLetterExchange(DLX).deadLetterRoutingKey(RK_ERROR).build();
    var cola2 = QueueBuilder.durable(COLA2).build();
    return new Declarables(
        exchange,
        dlx,
        cola1,
        cola2,
        BindingBuilder.bind(cola1).to(exchange).with(RK_OK),
        BindingBuilder.bind(cola2).to(exchange).with(RK_ERROR),
        BindingBuilder.bind(cola2).to(dlx).with(RK_ERROR));
  }

  @Bean
  MessageConverter jsonMessages(ObjectMapper json) {
    return new Jackson2JsonMessageConverter(json);
  }
}
