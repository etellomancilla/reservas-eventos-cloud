package cl.duoc.bff;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.*;

/**
 * Cola de compras del BFF. POST /api/bff/compras produce en {@value #COLA}; POST
 * /api/bff/compras/procesar la consume. Una compra que no se puede confirmar se rechaza y RabbitMQ
 * la mueve a {@value #ERRORES} por el dead-letter exchange.
 */
@Configuration
public class ColasConfig {
  public static final String EXCHANGE = "compras.exchange";
  public static final String DLX = "compras.dlx";
  public static final String COLA = "compras.pendientes";
  public static final String ERRORES = "compras.errores";
  public static final String RK_NUEVA = "compra.nueva";
  public static final String RK_ERROR = "compra.error";

  @Bean
  Declarables colasCompras() {
    var exchange = new DirectExchange(EXCHANGE, true, false);
    var dlx = new DirectExchange(DLX, true, false);
    var cola =
        QueueBuilder.durable(COLA).deadLetterExchange(DLX).deadLetterRoutingKey(RK_ERROR).build();
    var errores = QueueBuilder.durable(ERRORES).build();
    return new Declarables(
        exchange,
        dlx,
        cola,
        errores,
        BindingBuilder.bind(cola).to(exchange).with(RK_NUEVA),
        BindingBuilder.bind(errores).to(dlx).with(RK_ERROR));
  }

  @Bean
  MessageConverter jsonMessages(ObjectMapper json) {
    return new Jackson2JsonMessageConverter(json);
  }
}
