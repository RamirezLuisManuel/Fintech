package com.proyecto.servicios.controller;

import com.proyecto.servicios.config.CustomUserDetails;
import com.proyecto.servicios.entity.Cliente;
import com.proyecto.servicios.entity.Cuenta;
import com.proyecto.servicios.entity.Usuario;
import com.proyecto.servicios.exception.RecursoNoEncontradoException;
import com.proyecto.servicios.model.GenericResponse;
import com.proyecto.servicios.repositorys.CuentaRepository;
import com.proyecto.servicios.repositorys.UsuarioRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminController {

    private final UsuarioRepository usuarioRepository;
    private final CuentaRepository cuentaRepository;

    @PostMapping("/cuentas")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional(readOnly = true)
    public ResponseEntity<GenericResponse<List<Map<String, Object>>>> listarCuentasUsuarios() {
        List<Usuario> usuarios = usuarioRepository.findAll();
        List<Map<String, Object>> resultado = new ArrayList<>();

        for (Usuario u : usuarios) {
            Cliente c = u.getCliente();
            if (c == null) continue;
            List<Cuenta> cuentas = c.getCuentas();
            if (cuentas == null || cuentas.isEmpty()) continue;

            String nombreCompleto = Stream.of(
                            c.getNombre(),
                            c.getSegundoNombre(),
                            c.getApellidoPaterno(),
                            c.getApellidoMaterno())
                    .filter(s -> s != null && !s.isBlank())
                    .map(String::trim)
                    .collect(Collectors.joining(" "));

            for (Cuenta cta : cuentas) {
                resultado.add(buildAccountMap(u, c, cta, nombreCompleto));
            }
        }

        resultado.sort((a, b) -> Long.compare(
                ((Number) b.get("usuarioId")).longValue(),
                ((Number) a.get("usuarioId")).longValue()));

        return ResponseEntity.ok(GenericResponse.exito("Cuentas de usuarios obtenidas exitosamente", resultado));
    }

    @PatchMapping("/cuentas/saldo")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ResponseEntity<GenericResponse<Map<String, Object>>> actualizarSaldoCuenta(
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal CustomUserDetails principal) {
        if (body == null || body.get("numeroCuenta") == null || body.get("monto") == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "numeroCuenta y monto son obligatorios");
        }

        String numeroCuenta = body.get("numeroCuenta").toString().trim();
        String operacion = body.get("operacion") != null
                ? body.get("operacion").toString().trim().toUpperCase()
                : "SET";

        BigDecimal monto;
        try {
            monto = new BigDecimal(body.get("monto").toString().replace(",", "").trim())
                    .setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El monto proporcionado no es valido");
        }

        if (monto.compareTo(BigDecimal.ZERO) < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El monto no puede ser negativo");
        }
        if (monto.compareTo(new BigDecimal("10000000.00")) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El monto excede el limite permitido ($10,000,000.00)");
        }

        Cuenta cuenta = cuentaRepository.findByNumeroCuenta(numeroCuenta)
                .orElseThrow(() -> new RecursoNoEncontradoException("Cuenta no encontrada: " + numeroCuenta));

        if (principal != null && cuenta.getCliente() != null
                && (Objects.equals(cuenta.getCliente().getId(), principal.getClienteId())
                || (cuenta.getCliente().getCorreo() != null
                    && cuenta.getCliente().getCorreo().equalsIgnoreCase(principal.getUsername())))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Por politicas de seguridad, un administrador no puede modificar sus propios fondos ni datos.");
        }

        BigDecimal saldoActual = cuenta.getSaldo() != null ? cuenta.getSaldo() : BigDecimal.ZERO;
        BigDecimal retenido = cuenta.getSaldoRetenido() != null ? cuenta.getSaldoRetenido() : BigDecimal.ZERO;

        BigDecimal nuevoSaldo;
        if ("ADD".equals(operacion)) {
            if (monto.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El abono debe ser mayor a $0.00");
            }
            nuevoSaldo = saldoActual.add(monto);
        } else if ("SET".equals(operacion)) {
            if (monto.compareTo(retenido) < 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "El saldo no puede ser menor al saldo actualmente retenido ($" + retenido + ")");
            }
            nuevoSaldo = monto;
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Operacion no valida. Use SET o ADD");
        }

        cuenta.setSaldo(nuevoSaldo);
        cuenta.setUpdatedAt(LocalDateTime.now());
        cuentaRepository.save(cuenta);

        Cliente c = cuenta.getCliente();
        Usuario u = usuarioRepository.findByClienteCorreo(c.getCorreo()).orElse(null);
        String nombreCompleto = Stream.of(
                        c.getNombre(),
                        c.getSegundoNombre(),
                        c.getApellidoPaterno(),
                        c.getApellidoMaterno())
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .collect(Collectors.joining(" "));

        Map<String, Object> data = buildAccountMap(u, c, cuenta, nombreCompleto);
        return ResponseEntity.ok(GenericResponse.exito("Fondo actualizado exitosamente", data));
    }

    private Map<String, Object> buildAccountMap(Usuario u, Cliente c, Cuenta cta, String nombreCompleto) {
        BigDecimal saldo = cta.getSaldo() != null ? cta.getSaldo() : BigDecimal.ZERO;
        BigDecimal retenido = cta.getSaldoRetenido() != null ? cta.getSaldoRetenido() : BigDecimal.ZERO;
        BigDecimal disponible = saldo.subtract(retenido);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("usuarioId", u != null ? u.getId() : 0L);
        map.put("clienteId", c.getId());
        map.put("nombreCompleto", nombreCompleto);
        map.put("correo", c.getCorreo());
        map.put("rol", u != null && u.getRol() != null ? u.getRol() : "CLIENTE");
        map.put("activo", u != null ? Boolean.TRUE.equals(u.getActivo()) : Boolean.TRUE.equals(c.getActivo()));
        map.put("cuentaId", cta.getId());
        map.put("numeroCuenta", cta.getNumeroCuenta());
        map.put("saldo", saldo);
        map.put("saldoRetenido", retenido);
        map.put("saldoDisponible", disponible);
        return map;
    }
}
