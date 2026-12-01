package com.proyecto.servicios.config;

import com.proyecto.servicios.entity.Cliente;
import com.proyecto.servicios.entity.Cuenta;
import com.proyecto.servicios.entity.Domicilio;
import com.proyecto.servicios.entity.Usuario;
import com.proyecto.servicios.repositorys.ClienteRepository;
import com.proyecto.servicios.repositorys.CuentaRepository;
import com.proyecto.servicios.repositorys.UsuarioRepository;
import com.proyecto.servicios.service.TotpService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;

/**
 * Garantiza que exista un usuario Administrador activo para el panel de gestión de fondos.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AdminBootstrapConfig implements ApplicationRunner {

    private final ClienteRepository clienteRepository;
    private final CuentaRepository cuentaRepository;
    private final UsuarioRepository usuarioRepository;
    private final PasswordEncoder passwordEncoder;
    private final TotpService totpService;

    @Value("${fintech.admin.email:admin@fintech.com}")
    private String adminEmail;

    @Value("${fintech.admin.password:Admin123!}")
    private String adminPassword;

    @Value("${fintech.admin.pin:1234}")
    private String adminPin;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        try {
            Optional<Usuario> existing = usuarioRepository.findByClienteCorreo(adminEmail);
            if (existing.isPresent()) {
                Usuario u = existing.get();
                if (!"ADMIN".equalsIgnoreCase(u.getRol())) {
                    u.setRol("ADMIN");
                    usuarioRepository.save(u);
                }
                return;
            }

            if (clienteRepository.existsByCorreo(adminEmail)) {
                return;
            }

            Cliente adminCliente = new Cliente();
            adminCliente.setNombre("Admin");
            adminCliente.setSegundoNombre("Sistema");
            adminCliente.setApellidoPaterno("Fintech");
            adminCliente.setApellidoMaterno("GestoPago");
            adminCliente.setFechaNacimiento(LocalDate.of(1990, 1, 1));
            adminCliente.setCurp("ADMN900101HGTNRR01");
            adminCliente.setRfc("ADMN900101AA1");
            adminCliente.setSexo("M");
            adminCliente.setNacionalidad("Mexicana");
            adminCliente.setEstadoCivil("Soltero");
            adminCliente.setCorreo(adminEmail);
            adminCliente.setTelefonoMovil("4180000001");
            adminCliente.setOcupacion("Administrador");
            adminCliente.setEmpresa("Fintech GestoPago");
            adminCliente.setIngresoMensual(BigDecimal.ZERO);
            adminCliente.setActivo(true);

            Domicilio dom = new Domicilio();
            dom.setCalle("Av. Principal");
            dom.setNumeroExterior("1");
            dom.setColonia("Centro");
            dom.setMunicipio("Dolores Hidalgo");
            dom.setEstado("Guanajuato");
            dom.setCodigoPostal("37800");
            dom.setPais("México");
            dom.setCliente(adminCliente);
            adminCliente.setDomicilio(dom);

            clienteRepository.save(adminCliente);

            Cuenta cuenta = new Cuenta();
            cuenta.setCliente(adminCliente);
            cuenta.setNumeroCuenta("9900000001");
            cuenta.setSaldo(new BigDecimal("0.00"));
            cuenta.setActivo(true);
            cuentaRepository.save(cuenta);

            Usuario adminUser = new Usuario();
            adminUser.setCliente(adminCliente);
            adminUser.setPassword(passwordEncoder.encode(adminPassword));
            adminUser.setPin(passwordEncoder.encode(adminPin));
            adminUser.setTotpSecret(totpService.generateSecret());
            adminUser.setRol("ADMIN");
            adminUser.setActivo(true);
            adminUser.setFaceIdEnabled(false);
            usuarioRepository.save(adminUser);

            log.info("Cuenta administradora inicial creada: {}", adminEmail);
        } catch (Exception ex) {
            log.warn("No se pudo inicializar cuenta administradora por defecto: {}", ex.getMessage());
        }
    }
}
