package cl.duoc.mensajeria;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:mensajeria;DB_CLOSE_DELAY=-1",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "azure.tenant-id=11111111-1111-1111-1111-111111111111",
      "azure.client-id=22222222-2222-2222-2222-222222222222"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
class MensajeriaIntegrationTest {
  static final SimpleGrantedAuthority GESTION = new SimpleGrantedAuthority("ROLE_Tickets.Gestion");
  static final SimpleGrantedAuthority DESCARGA = new SimpleGrantedAuthority("ROLE_Tickets.Descarga");

  @Autowired MockMvc mvc;
  @Autowired ConsumidorService consumidor;
  @Autowired TicketColaRepository repo;
  @Autowired ObjectMapper json;
  @MockitoBean RabbitTemplate rabbit;
  Channel channel;
  final Deque<GetResponse> cola1 = new ArrayDeque<>();
  final Deque<GetResponse> cola2 = new ArrayDeque<>();
  long tags;

  @BeforeEach
  void setup() throws Exception {
    repo.deleteAll();
    channel = mock(Channel.class);
    when(rabbit.execute(any())).thenAnswer(i -> ((ChannelCallback<?>) i.getArgument(0)).doInRabbit(channel));
    when(channel.basicGet(eq(ColasConfig.COLA1), eq(false))).thenAnswer(i -> cola1.poll());
    when(channel.basicGet(eq(ColasConfig.COLA2), eq(false))).thenAnswer(i -> cola2.poll());
    when(channel.messageCount(ColasConfig.COLA1)).thenAnswer(i -> (long) cola1.size());
    when(channel.messageCount(ColasConfig.COLA2)).thenReturn(7L);
  }

  TicketMensaje mensaje(String resultado) {
    return new TicketMensaje(
        UUID.randomUUID(), "GENERAR", resultado, UUID.randomUUID(), UUID.randomUUID(),
        UUID.randomUUID(), "usuarioX", "Ana Pérez", "A-10", new BigDecimal("15000"),
        "evento1/usuarioX/ticket1.pdf", "SINCRONIZADO", null, Instant.now());
  }

  GetResponse entrega(byte[] body, Map<String, Object> headers) {
    var props = new AMQP.BasicProperties.Builder().headers(headers).build();
    return new GetResponse(new Envelope(++tags, false, "tickets.exchange", "ticket.ok"), props, body, 0);
  }

  GetResponse entrega(TicketMensaje m) throws Exception {
    return entrega(json.writeValueAsBytes(m), null);
  }

  @Test
  void consumesQueue1AndSavesTicketsInOracleTable() throws Exception {
    var ok = mensaje("OK");
    cola1.add(entrega(ok));
    cola1.add(entrega(mensaje("OK")));
    var r = consumidor.procesar(50);
    assertThat(r.leidos()).isEqualTo(2);
    assertThat(r.guardados()).isEqualTo(2);
    assertThat(r.enviadosACola2()).isZero();
    assertThat(r.pendientesCola1()).isZero();
    verify(channel).basicAck(1, false);
    verify(channel).basicAck(2, false);
    var guardado = repo.findById(ok.mensajeId().toString()).orElseThrow();
    assertThat(guardado.ticketId).isEqualTo(ok.ticketId().toString());
    assertThat(guardado.s3Key).isEqualTo(ok.s3Key());
    assertThat(guardado.precio).isEqualByComparingTo("15000");
  }

  @Test
  void invalidMessagesAreRejectedToQueue2ByDeadLetter() throws Exception {
    cola1.add(entrega("no es json".getBytes(), null));
    cola1.add(entrega(mensaje("ERROR")));
    cola1.add(entrega(mensaje("OK")));
    var r = consumidor.procesar(50);
    assertThat(r.guardados()).isEqualTo(1);
    assertThat(r.enviadosACola2()).isEqualTo(2);
    verify(channel).basicNack(1, false, false); // requeue=false -> dead-letter a la cola 2
    verify(channel).basicNack(2, false, false);
    verify(channel).basicAck(3, false);
  }

  @Test
  void repeatedMessageIsAcknowledgedOnce() throws Exception {
    var m = mensaje("OK");
    cola1.add(entrega(m));
    cola1.add(entrega(m));
    var r = consumidor.procesar(50);
    assertThat(r.guardados()).isEqualTo(1);
    assertThat(r.duplicados()).isEqualTo(1);
    assertThat(repo.count()).isEqualTo(1);
  }

  @Test
  void respectsMaxAndReportsPending() throws Exception {
    for (int i = 0; i < 5; i++) cola1.add(entrega(mensaje("OK")));
    var r = consumidor.procesar(2);
    assertThat(r.guardados()).isEqualTo(2);
    assertThat(r.pendientesCola1()).isEqualTo(3);
  }

  @Test
  void peeksQueue2WithoutRemovingMessages() throws Exception {
    var m = mensaje("ERROR");
    cola2.add(entrega(json.writeValueAsBytes(m), null));
    cola2.add(entrega(json.writeValueAsBytes(mensaje("OK")), Map.of("x-death", List.of())));
    var e = consumidor.errores(20);
    assertThat(e.mensajes()).hasSize(2);
    assertThat(e.mensajes().get(0).mensaje()).containsEntry("resultado", "ERROR");
    assertThat(e.mensajes().get(0).origen()).contains("ms-tickets");
    assertThat(e.mensajes().get(1).origen()).contains("dead-letter");
    verify(channel).basicNack(2, true, true); // se devuelven a la cola 2
  }

  @Test
  void restEndpointsRequireGestionRole() throws Exception {
    cola1.add(entrega(mensaje("OK")));
    mvc.perform(post("/api/mensajes/procesar")).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/mensajes/procesar").with(jwt().authorities(DESCARGA)))
        .andExpect(status().isForbidden());
    mvc.perform(post("/api/mensajes/procesar").with(jwt().authorities(GESTION)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.guardados").value(1));
    mvc.perform(get("/api/mensajes").with(jwt().authorities(GESTION)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].operacion").value("GENERAR"));
    mvc.perform(get("/api/mensajes/colas").with(jwt().authorities(GESTION)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.mensajesCola2").value(7));
    mvc.perform(get("/api/mensajes/errores").with(jwt().authorities(GESTION)))
        .andExpect(status().isOk());
    mvc.perform(post("/api/mensajes/procesar?max=0").with(jwt().authorities(GESTION)))
        .andExpect(status().isBadRequest());
  }

  @Test
  void healthIsPublic() throws Exception {
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
  }
}
