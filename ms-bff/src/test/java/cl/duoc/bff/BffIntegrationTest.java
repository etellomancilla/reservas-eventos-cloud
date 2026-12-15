package cl.duoc.bff;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.*;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.*;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:bff;DB_CLOSE_DELAY=-1",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "b2c.tenant-name=tiendatest",
      "b2c.tenant-id=11111111-1111-1111-1111-111111111111",
      "b2c.api-client-id=33333333-3333-3333-3333-333333333333"
    })
@ActiveProfiles("test")
@AutoConfigureMockMvc
class BffIntegrationTest {
  static final SimpleGrantedAuthority LEER = new SimpleGrantedAuthority("SCOPE_Eventos.Leer");
  static final SimpleGrantedAuthority COMPRAR = new SimpleGrantedAuthority("SCOPE_Compras.Crear");
  static final SimpleGrantedAuthority CLIENTE = new SimpleGrantedAuthority("ROLE_CLIENTE");
  static final SimpleGrantedAuthority ADMIN = new SimpleGrantedAuthority("ROLE_ADMIN");
  static final UUID EVENTO = UUID.randomUUID();

  @Autowired MockMvc mvc;
  @Autowired CompraRepository repo;
  @Autowired ObjectMapper json;
  @MockitoBean RabbitTemplate rabbit;
  @MockitoBean BackendClient backend;
  @MockitoBean ServiceToken token;
  Channel channel;
  final Deque<GetResponse> cola = new ArrayDeque<>();
  final List<CompraMensaje> publicados = new ArrayList<>();
  long tags;

  @BeforeEach
  void setup() throws Exception {
    repo.deleteAll();
    channel = mock(Channel.class);
    when(rabbit.execute(any())).thenAnswer(i -> ((ChannelCallback<?>) i.getArgument(0)).doInRabbit(channel));
    when(channel.basicGet(eq(ColasConfig.COLA), eq(false))).thenAnswer(i -> cola.poll());
    when(channel.messageCount(ColasConfig.COLA)).thenAnswer(i -> (long) cola.size());
    when(channel.messageCount(ColasConfig.ERRORES)).thenReturn(3L);
    doAnswer(
            i -> {
              CompraMensaje m = i.getArgument(2);
              publicados.add(m);
              cola.add(entrega(json.writeValueAsBytes(m)));
              return null;
            })
        .when(rabbit)
        .convertAndSend(eq(ColasConfig.EXCHANGE), eq(ColasConfig.RK_NUEVA), any(Object.class), any(MessagePostProcessor.class));
    when(backend.evento(EVENTO))
        .thenReturn(
            new BackendClient.Evento(
                EVENTO, "Concierto", Instant.now().plus(10, ChronoUnit.DAYS),
                new BigDecimal("15000.00"), 100, 5));
  }

  GetResponse entrega(byte[] body) {
    return new GetResponse(
        new Envelope(++tags, false, ColasConfig.EXCHANGE, ColasConfig.RK_NUEVA),
        new AMQP.BasicProperties(), body, 0);
  }

  static JwtRequestPostProcessor usuario(String oid, SimpleGrantedAuthority... extra) {
    var auth = new ArrayList<org.springframework.security.core.GrantedAuthority>(List.of(LEER, COMPRAR, CLIENTE));
    auth.addAll(List.of(extra));
    return jwt()
        .jwt(j -> j.subject(oid).claim("oid", oid).claim("name", "Ana Pérez").claim("emails", List.of("ana@correo.cl")))
        .authorities(auth);
  }

  String comprar(String oid, int cantidad) throws Exception {
    var res =
        mvc.perform(
                post("/api/bff/compras")
                    .with(usuario(oid))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"eventoId\":\"" + EVENTO + "\",\"cantidad\":" + cantidad + "}"))
            .andExpect(status().isAccepted())
            .andReturn();
    return json.readTree(res.getResponse().getContentAsString()).get("compraId").asText();
  }

  @Test
  void endpointsRequireB2cTokenScopesAndRoles() throws Exception {
    mvc.perform(get("/api/bff/eventos")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/bff/eventos").with(jwt().authorities(CLIENTE))).andExpect(status().isForbidden());
    when(backend.eventos()).thenReturn(List.of());
    mvc.perform(get("/api/bff/eventos").with(usuario("u1"))).andExpect(status().isOk());
    mvc.perform(post("/api/bff/compras/procesar").with(usuario("u1"))).andExpect(status().isForbidden());
    mvc.perform(get("/api/bff/colas").with(usuario("u1"))).andExpect(status().isForbidden());
    mvc.perform(
            post("/api/bff/eventos").with(usuario("u1")).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/bff/colas").with(usuario("adm", ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.conError").value(3));
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
  }

  @Test
  void purchaseReturnsSummaryAndIsPublishedToQueue() throws Exception {
    mvc.perform(
            post("/api/bff/compras")
                .with(usuario("u1"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventoId\":\"" + EVENTO + "\",\"cantidad\":3}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.estado").value("EN_COLA"))
        .andExpect(jsonPath("$.evento.nombre").value("Concierto"))
        .andExpect(jsonPath("$.cantidad").value(3))
        .andExpect(jsonPath("$.precioUnitario").value(15000.00))
        .andExpect(jsonPath("$.total").value(45000.00));
    assertThat(publicados).hasSize(1);
    assertThat(publicados.get(0).usuarioId()).isEqualTo("u1");
    assertThat(repo.findAll()).singleElement().satisfies(c -> assertThat(c.estado).isEqualTo(Compra.Estado.EN_COLA));
  }

  @Test
  void purchaseIsRejectedWhenNotEnoughSeatsPastEventOrInvalidQuantity() throws Exception {
    var body = "{\"eventoId\":\"" + EVENTO + "\",\"cantidad\":6}";
    mvc.perform(post("/api/bff/compras").with(usuario("u1")).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("Solo quedan 5 entradas para este evento"));
    mvc.perform(
            post("/api/bff/compras").with(usuario("u1")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventoId\":\"" + EVENTO + "\",\"cantidad\":0}"))
        .andExpect(status().isBadRequest());
    var pasado = UUID.randomUUID();
    when(backend.evento(pasado))
        .thenReturn(new BackendClient.Evento(pasado, "Pasado", Instant.now().minusSeconds(60), BigDecimal.TEN, 10, 10));
    mvc.perform(
            post("/api/bff/compras").with(usuario("u1")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventoId\":\"" + pasado + "\",\"cantidad\":1}"))
        .andExpect(status().isConflict());
    assertThat(publicados).isEmpty();
    assertThat(repo.count()).isZero();
  }

  @Test
  void consumerConfirmsPurchaseCreatingReservationsAndTickets() throws Exception {
    var id = comprar("u1", 2);
    var r1 = UUID.randomUUID();
    var r2 = UUID.randomUUID();
    var t1 = UUID.randomUUID();
    var t2 = UUID.randomUUID();
    when(backend.reservarPagada(EVENTO, "u1"))
        .thenReturn(new BackendClient.Reserva(r1, EVENTO, "u1", "PAGADA"), new BackendClient.Reserva(r2, EVENTO, "u1", "PAGADA"));
    when(backend.crearTicket(r1, "Ana Pérez", "General 1/2")).thenReturn(new BackendClient.Ticket(t1, r1, "General 1/2", "SINCRONIZADO", "k1"));
    when(backend.crearTicket(r2, "Ana Pérez", "General 2/2")).thenReturn(new BackendClient.Ticket(t2, r2, "General 2/2", "SINCRONIZADO", "k2"));

    mvc.perform(post("/api/bff/compras/procesar").with(usuario("adm", ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.leidas").value(1))
        .andExpect(jsonPath("$.confirmadas").value(1))
        .andExpect(jsonPath("$.pendientes").value(0));
    verify(channel).basicAck(1, false);
    var c = repo.findById(id).orElseThrow();
    assertThat(c.estado).isEqualTo(Compra.Estado.CONFIRMADA);
    assertThat(c.ticketIds).isEqualTo(t1 + "," + t2);

    when(backend.pdf(t1)).thenReturn("%PDF-1".getBytes());
    when(backend.pdf(t2)).thenReturn("%PDF-2".getBytes());
    var zip =
        mvc.perform(get("/api/bff/compras/" + id + "/entradas").with(usuario("u1")))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray();
    var nombres = new ArrayList<String>();
    try (var in = new ZipInputStream(new ByteArrayInputStream(zip))) {
      for (var e = in.getNextEntry(); e != null; e = in.getNextEntry()) nombres.add(e.getName());
    }
    assertThat(nombres).containsExactly("entrada-1-" + t1 + ".pdf", "entrada-2-" + t2 + ".pdf");
    mvc.perform(get("/api/bff/compras/" + id + "/entradas").with(usuario("otro"))).andExpect(status().isNotFound());
  }

  @Test
  void failedPurchaseIsRolledBackAndDeadLettered() throws Exception {
    var id = comprar("u1", 2);
    var r1 = UUID.randomUUID();
    var r2 = UUID.randomUUID();
    var t1 = UUID.randomUUID();
    when(backend.reservarPagada(EVENTO, "u1"))
        .thenReturn(new BackendClient.Reserva(r1, EVENTO, "u1", "PAGADA"), new BackendClient.Reserva(r2, EVENTO, "u1", "PAGADA"));
    when(backend.crearTicket(eq(r1), any(), any())).thenReturn(new BackendClient.Ticket(t1, r1, "General 1/2", "SINCRONIZADO", "k1"));
    when(backend.crearTicket(eq(r2), any(), any()))
        .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "No se pudo contactar ms-tickets"));

    mvc.perform(post("/api/bff/compras/procesar").with(usuario("adm", ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rechazadas").value(1));
    verify(channel).basicNack(1, false, false);
    verify(backend).eliminarTicket(t1);
    verify(backend).cancelarReserva(r1);
    verify(backend).cancelarReserva(r2);
    var c = repo.findById(id).orElseThrow();
    assertThat(c.estado).isEqualTo(Compra.Estado.RECHAZADA);
    assertThat(c.motivo).isEqualTo("No se pudo contactar ms-tickets");
    mvc.perform(get("/api/bff/compras/" + id + "/entradas").with(usuario("u1"))).andExpect(status().isConflict());
  }

  @Test
  void invalidAndRepeatedMessagesAreHandled() throws Exception {
    var id = comprar("u1", 1);
    var repetido = cola.peek().getBody();
    cola.add(entrega("no es json".getBytes()));
    var r = UUID.randomUUID();
    when(backend.reservarPagada(EVENTO, "u1")).thenReturn(new BackendClient.Reserva(r, EVENTO, "u1", "PAGADA"));
    when(backend.crearTicket(eq(r), any(), any())).thenReturn(new BackendClient.Ticket(UUID.randomUUID(), r, "General 1/1", "SINCRONIZADO", "k"));
    cola.add(entrega(repetido));
    mvc.perform(post("/api/bff/compras/procesar").with(usuario("adm", ADMIN)))
        .andExpect(jsonPath("$.leidas").value(3))
        .andExpect(jsonPath("$.confirmadas").value(1))
        .andExpect(jsonPath("$.rechazadas").value(1))
        .andExpect(jsonPath("$.duplicadas").value(1));
    verify(channel).basicAck(1, false); // compra confirmada
    verify(channel).basicNack(2, false, false); // ilegible -> compras.errores
    verify(channel).basicAck(3, false); // repetida: ya estaba confirmada
    verify(backend, times(1)).reservarPagada(any(), any());
    assertThat(repo.findById(id).orElseThrow().estado).isEqualTo(Compra.Estado.CONFIRMADA);
  }

  @Test
  void usersSeeOnlyTheirPurchasesUnlessAdmin() throws Exception {
    comprar("u1", 1);
    comprar("u2", 2);
    mvc.perform(get("/api/bff/compras").with(usuario("u1"))).andExpect(jsonPath("$.length()").value(1));
    mvc.perform(get("/api/bff/compras?todas=true").with(usuario("u1"))).andExpect(jsonPath("$.length()").value(1));
    mvc.perform(get("/api/bff/compras?todas=true").with(usuario("adm", ADMIN))).andExpect(jsonPath("$.length()").value(2));
    mvc.perform(get("/api/bff/me").with(usuario("adm", ADMIN)))
        .andExpect(jsonPath("$.nombre").value("Ana Pérez"))
        .andExpect(jsonPath("$.roles[?(@ == 'ADMIN')]").exists());
  }

  @Test
  void b2cTokensAreValidatedAndJobTitleAdminBecomesRole() {
    var v = SecurityConfig.validator("tiendatest", "11111111-1111-1111-1111-111111111111", "B2C_1_signupsignin", "33333333-3333-3333-3333-333333333333");
    var ok = token("https://tiendatest.b2clogin.com/11111111-1111-1111-1111-111111111111/v2.0/", "33333333-3333-3333-3333-333333333333", null);
    assertThat(v.validate(ok).hasErrors()).isFalse();
    var tfp = token("https://tiendatest.b2clogin.com/tfp/11111111-1111-1111-1111-111111111111/b2c_1_signupsignin/v2.0/", "33333333-3333-3333-3333-333333333333", null);
    assertThat(v.validate(tfp).hasErrors()).isFalse();
    assertThat(v.validate(token("https://tiendatest.b2clogin.com/tfp/11111111-1111-1111-1111-111111111111/otra_politica/v2.0/", "33333333-3333-3333-3333-333333333333", null)).hasErrors()).isTrue();
    assertThat(v.validate(token("https://login.microsoftonline.com/11111111-1111-1111-1111-111111111111/v2.0", "33333333-3333-3333-3333-333333333333", null)).hasErrors()).isTrue();
    assertThat(v.validate(token("https://tiendatest.b2clogin.com/11111111-1111-1111-1111-111111111111/v2.0/", "otra-app", null)).hasErrors()).isTrue();

    var conv = SecurityConfig.b2cAuthorities("ADMIN");
    var admin = conv.convert(token(ok.getIssuer().toString(), "x", "ADMIN")).getAuthorities().stream().map(a -> a.getAuthority()).toList();
    assertThat(admin).contains("ROLE_ADMIN", "ROLE_CLIENTE", "SCOPE_Eventos.Leer", "SCOPE_Compras.Crear");
    var cliente = conv.convert(token(ok.getIssuer().toString(), "x", "Vendedor")).getAuthorities().stream().map(a -> a.getAuthority()).toList();
    assertThat(cliente).contains("ROLE_CLIENTE").doesNotContain("ROLE_ADMIN");
  }

  static Jwt token(String iss, String aud, String jobTitle) {
    var b =
        Jwt.withTokenValue("t")
            .header("alg", "RS256")
            .issuer(iss)
            .audience(List.of(aud))
            .subject("u1")
            .claim("scp", "Eventos.Leer Compras.Crear")
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(300));
    if (jobTitle != null) b.claim("jobTitle", jobTitle);
    return b.build();
  }
}
