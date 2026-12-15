package cl.duoc.bff;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CompraRepository extends JpaRepository<Compra, String> {
  List<Compra> findByUsuarioIdOrderByCreadaEnDesc(String usuarioId, Pageable page);

  List<Compra> findAllByOrderByCreadaEnDesc(Pageable page);
}
