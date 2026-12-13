package cl.duoc.mensajeria;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TicketColaRepository extends JpaRepository<TicketCola, String> {
  List<TicketCola> findByEventoIdOrderByGuardadoEnDesc(String eventoId, Pageable page);

  List<TicketCola> findByTicketIdOrderByGuardadoEnDesc(String ticketId, Pageable page);

  List<TicketCola> findAllByOrderByGuardadoEnDesc(Pageable page);
}
