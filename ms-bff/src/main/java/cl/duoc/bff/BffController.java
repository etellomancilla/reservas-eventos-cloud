package cl.duoc.bff;

import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

/** Backend for Frontend: único punto de entrada del frontend de la tienda. */
@RestController
@RequestMapping("/api/bff")
public class BffController {
  private final CompraService service;
  private final BackendClient backend;

  public BffController(CompraService service, BackendClient backend) {
    this.service = service;
    this.backend = backend;
  }

  static boolean admin(Authentication auth) {
    return auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
  }

  @GetMapping("/me")
  public Api.Usuario me(@AuthenticationPrincipal Jwt jwt, Authentication auth) {
    var autoridades = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    return new Api.Usuario(
        CompraService.usuarioId(jwt),
        CompraService.nombre(jwt),
        CompraService.email(jwt),
        autoridades.stream().filter(a -> a.startsWith("ROLE_")).map(a -> a.substring(5)).toList(),
        autoridades.stream().filter(a -> a.startsWith("SCOPE_")).map(a -> a.substring(6)).toList());
  }

  @GetMapping("/eventos")
  public List<BackendClient.Evento> eventos() {
    return backend.eventos();
  }

  @PostMapping("/eventos")
  @ResponseStatus(HttpStatus.CREATED)
  public BackendClient.EventoCreado crearEvento(@Valid @RequestBody Api.NuevoEvento body) {
    return backend.crearEvento(body);
  }

  /** Productor: registra la compra y la deja en la cola compras.pendientes. */
  @PostMapping("/compras")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public Api.Resumen comprar(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Api.NuevaCompra body) {
    return service.crear(jwt, body);
  }

  /** Consumidor: procesa las compras pendientes de la cola. */
  @PostMapping("/compras/procesar")
  public Api.Procesamiento procesar(@RequestParam(defaultValue = "10") int max) {
    return service.procesar(max);
  }

  @GetMapping("/compras")
  public List<Api.Resumen> compras(
      @AuthenticationPrincipal Jwt jwt,
      Authentication auth,
      @RequestParam(defaultValue = "false") boolean todas) {
    return service.listar(jwt, todas, admin(auth));
  }

  @GetMapping("/compras/{id}")
  public Api.Resumen compra(@AuthenticationPrincipal Jwt jwt, Authentication auth, @PathVariable String id) {
    return Api.Resumen.de(service.compra(jwt, id, admin(auth)));
  }

  @GetMapping("/compras/{id}/entradas")
  public ResponseEntity<byte[]> entradas(
      @AuthenticationPrincipal Jwt jwt, Authentication auth, @PathVariable String id) {
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/zip"))
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"entradas-" + id + ".zip\"")
        .body(service.entradas(jwt, id, admin(auth)));
  }

  @GetMapping("/colas")
  public Api.EstadoColas colas() {
    return service.colas();
  }
}
