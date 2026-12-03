package com.proyecto.servicios.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proyecto.servicios.entity.Cliente;
import com.proyecto.servicios.entity.Cuenta;
import com.proyecto.servicios.entity.Usuario;
import com.proyecto.servicios.entity.gestopago.GestoPagoProduct;
import com.proyecto.servicios.entity.gestopago.GestoPagoTransaction;
import com.proyecto.servicios.entity.gestopago.GestoPagoTransactionStatus;
import com.proyecto.servicios.exception.RecursoNoEncontradoException;
import com.proyecto.servicios.model.gestopago.GestoPagoSendTxPayload;
import com.proyecto.servicios.model.gestopago.GestoPagoTxResponse;
import com.proyecto.servicios.model.request.gestopago.PaymentChallengeRequest;
import com.proyecto.servicios.model.request.gestopago.PaymentConfirmRequest;
import com.proyecto.servicios.model.request.gestopago.PaymentConsultaRequest;
import com.proyecto.servicios.model.request.gestopago.PaymentRequest;
import com.proyecto.servicios.model.response.gestopago.PaymentChallengeResponse;
import com.proyecto.servicios.model.response.gestopago.PaymentTransactionResponse;
import com.proyecto.servicios.repositorys.CuentaRepository;
import com.proyecto.servicios.repositorys.UsuarioRepository;
import com.proyecto.servicios.repositorys.gestopago.GestoPagoProductRepository;
import com.proyecto.servicios.repositorys.gestopago.GestoPagoTransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor(onConstructor_ = {@Autowired})
@Slf4j
public class GestoPagoPaymentService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final DateTimeFormatter GESTOPAGO_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final List<GestoPagoTransactionStatus> RECONCILABLE = List.of(
            GestoPagoTransactionStatus.PROCESSING, GestoPagoTransactionStatus.UNKNOWN);

    private final UsuarioRepository usuarioRepository;
    private final CuentaRepository cuentaRepository;
    private final GestoPagoProductRepository productRepository;
    private final GestoPagoTransactionRepository transactionRepository;
    private final GestoPagoTransactionStateService stateService;
    private final PaymentOtpService otpService;
    private final PaymentEmailService emailService;
    private final GestoPagoGatewayService gatewayService;
    private final ObjectMapper objectMapper;
    private final GestoPagoPaymentValidator paymentValidator;
    private final PasswordEncoder passwordEncoder;

    @Autowired(required = false)
    private EmailNotificationService emailNotificationService;

    @Value("${gestopago.commercial-unit:083}")
    private String commercialUnit;

    @Value("${gestopago.time-zone:America/Mexico_City}")
    private String timeZone;

    // Constructor de compatibilidad para pruebas unitarias existentes
    public GestoPagoPaymentService(
            UsuarioRepository usuarioRepository, CuentaRepository cuentaRepository,
            GestoPagoProductRepository productRepository, GestoPagoTransactionRepository transactionRepository,
            GestoPagoTransactionStateService stateService, PaymentOtpService otpService,
            PaymentEmailService emailService, GestoPagoGatewayService gatewayService, ObjectMapper objectMapper) {
        this(usuarioRepository, cuentaRepository, productRepository, transactionRepository,
                stateService, otpService, emailService, gatewayService, objectMapper,
                new GestoPagoPaymentValidator(gatewayService, objectMapper),
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder());
    }

    /**
     * Endpoint unificado de pago con PIN de autorizacion (Un solo paso)
     */
    public PaymentTransactionResponse procesarPago(
            PaymentRequest request, String idempotencyKeyHeader, Long authenticatedUserId) {
        String idempotencyKey = paymentValidator.resolveIdempotencyKey(request, idempotencyKeyHeader);

        // 1. Validar idempotencia si ya fue procesada
        GestoPagoTransaction existing = transactionRepository.findByIdempotencyKey(idempotencyKey).orElse(null);
        if (existing != null) {
            paymentValidator.validateSameIdempotentRequest(existing, request, authenticatedUserId);
            return PaymentTransactionResponse.fromEntity(existing);
        }

        // 2. Cargar entidades
        Usuario usuario = usuarioRepository.findById(authenticatedUserId)
                .orElseThrow(() -> new RecursoNoEncontradoException("Usuario autenticado no encontrado"));
        Cliente cliente = usuario.getCliente();
        Cuenta cuenta = cuentaRepository.findByNumeroCuenta(request.getNumeroCuenta().trim())
                .orElseThrow(() -> new RecursoNoEncontradoException("Cuenta no encontrada"));
        GestoPagoProduct product = productRepository.findById(request.getIdProducto())
                .orElseThrow(() -> new RecursoNoEncontradoException("Producto de GestoPago no encontrado"));

        // 3. Validar PIN de seguridad hasheado en BD
        paymentValidator.validatePin(usuario, request.getPin(), passwordEncoder);

        // 4. Validar recursos, saldo y reglas de producto
        paymentValidator.validateResources(usuario, cliente, cuenta);
        try {
            paymentValidator.validateAvailableBalance(cuenta, request.getMonto());
        } catch (ResponseStatusException balanceEx) {
            if (emailNotificationService != null && cliente != null
                    && cliente.getCorreo() != null && !cliente.getCorreo().isBlank()) {
                String nombreCompleto = java.util.stream.Stream.of(
                                cliente.getNombre(),
                                cliente.getSegundoNombre(),
                                cliente.getApellidoPaterno(),
                                cliente.getApellidoMaterno())
                        .filter(s -> s != null && !s.isBlank())
                        .map(String::trim)
                        .collect(java.util.stream.Collectors.joining(" "));
                String productoDesc = (product.getServicio() != null ? product.getServicio() + " - " : "") + product.getProducto();
                emailNotificationService.sendPurchaseFailedEmail(
                        cliente.getCorreo(),
                        nombreCompleto,
                        productoDesc,
                        request.getMonto(),
                        "N/A",
                        "SALDO_INSUFICIENTE",
                        balanceEx.getReason() != null ? balanceEx.getReason() : "Saldo disponible insuficiente para realizar el pago",
                        LocalDateTime.now(),
                        product.getLegend());
            }
            throw balanceEx;
        }
        GestoPagoPaymentValidator.ValidatedPayment validated =
                paymentValidator.validateProductAndBuildInput(product, request);

        // 5. Crear transaccion y reservar saldo atomicamente
        String upc = generateUniqueUpc();
        String horaLocal = LocalDateTime.now(ZoneId.of(timeZone)).format(GESTOPAGO_TIME);

        GestoPagoTransaction tx = new GestoPagoTransaction();
        tx.setId(UUID.randomUUID());
        tx.setIdempotencyKey(idempotencyKey);
        tx.setUpc(upc);
        tx.setUsuario(usuario);
        tx.setCliente(cliente);
        tx.setCuenta(cuenta);
        tx.setIdProducto(product.getIdProducto());
        tx.setIdServicio(product.getIdServicio());
        tx.setTipoFront(product.getTipoFront());
        tx.setIdCatTipoServicio(product.getIdCatTipoServicio());
        tx.setTelefono(validated.telefono());
        tx.setReferencia(validated.referencia());
        tx.setMonto(request.getMonto());
        tx.setLegend(product.getLegend());
        tx.setUnidad(commercialUnit);
        tx.setHoraLocal(horaLocal);

        String payloadJson = buildSendPayloadJson(tx, horaLocal);
        tx.setPayloadJson(payloadJson);

        try {
            tx = stateService.createAndReserve(tx);
        } catch (DataIntegrityViolationException ex) {
            GestoPagoTransaction concurrent = transactionRepository.findByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> ex);
            paymentValidator.validateSameIdempotentRequest(concurrent, request, authenticatedUserId);
            return PaymentTransactionResponse.fromEntity(concurrent);
        }

        // 6. Verificar referencia si tipoFront == 4 y enviar a GestoPago sendTx.do
        try {
            if (Integer.valueOf(4).equals(product.getTipoFront())) {
                GestoPagoTxResponse verifyResponse = GestoPagoTxXmlParser.normalizeResponse(
                        paymentValidator.verifyReferenceCheck(product, validated.referencia()));
                if (verifyResponse == null || !verifyResponse.isSuccessfulSendTx()) {
                    GestoPagoTxResponse failedVerify = verifyResponse != null
                            ? verifyResponse
                            : GestoPagoTxXmlParser.buildIpBlockedResponse();
                    GestoPagoTransaction failedTx = stateService.markFailed(tx.getId(), failedVerify);
                    notifyPurchaseOutcome(cliente, product, failedTx);
                    PaymentTransactionResponse dto = PaymentTransactionResponse.fromEntity(failedTx);
                    dto.setProductoNombre(product.getProducto());
                    dto.setServicioNombre(product.getServicio());
                    return dto;
                }
            }

            GestoPagoTxResponse response = GestoPagoTxXmlParser.normalizeResponse(gatewayService.sendTx(payloadJson));
            GestoPagoTransaction result = response.isSuccessfulSendTx()
                    ? stateService.markSucceeded(tx.getId(), response)
                    : ("06".equals(response.getCodigo()) || response.getCodigo() == null)
                    ? stateService.markUnknown(tx.getId(), response, "GestoPago no confirmo de forma concluyente")
                    : stateService.markFailed(tx.getId(), response);
            notifyPurchaseOutcome(cliente, product, result);
            PaymentTransactionResponse dto = PaymentTransactionResponse.fromEntity(result);
            dto.setProductoNombre(product.getProducto());
            dto.setServicioNombre(product.getServicio());
            return dto;
        } catch (feign.FeignException ex) {
            if (ex.status() == 401 || ex.status() == 403
                    || GestoPagoTxXmlParser.isIpValidationFailure(null, ex.contentUTF8())) {
                log.warn("GestoPago rechazo acceso por IP/Auth en sendTx para operationId={}", tx.getId());
                GestoPagoTransaction failed = stateService.markFailed(
                        tx.getId(), GestoPagoTxXmlParser.buildIpBlockedResponse());
                notifyPurchaseOutcome(cliente, product, failed);
                PaymentTransactionResponse dto = PaymentTransactionResponse.fromEntity(failed);
                dto.setProductoNombre(product.getProducto());
                dto.setServicioNombre(product.getServicio());
                return dto;
            }
            log.warn("Resultado incierto (FeignException {}) en sendTx para operationId={}: {}", ex.status(), tx.getId(), ex.getMessage());
            GestoPagoTransaction unknown = stateService.markUnknown(
                    tx.getId(), null, "Sin respuesta concluyente de GestoPago; pendiente de confirmacion");
            PaymentTransactionResponse dto = PaymentTransactionResponse.fromEntity(unknown);
            dto.setProductoNombre(product.getProducto());
            dto.setServicioNombre(product.getServicio());
            return dto;
        } catch (IllegalStateException ex) {
            log.warn("Error de estado/autenticacion previo en GestoPago para operationId={}: {}", tx.getId(), ex.getMessage());
            GestoPagoTransaction failed = stateService.markFailed(
                    tx.getId(), GestoPagoTxXmlParser.buildIpBlockedResponse());
            notifyPurchaseOutcome(cliente, product, failed);
            PaymentTransactionResponse dto = PaymentTransactionResponse.fromEntity(failed);
            dto.setProductoNombre(product.getProducto());
            dto.setServicioNombre(product.getServicio());
            return dto;
        } catch (RuntimeException ex) {
            if (GestoPagoTxXmlParser.isIpValidationFailure(null, ex.getMessage())) {
                GestoPagoTransaction failed = stateService.markFailed(
                        tx.getId(), GestoPagoTxXmlParser.buildIpBlockedResponse());
                notifyPurchaseOutcome(cliente, product, failed);
                PaymentTransactionResponse dto = PaymentTransactionResponse.fromEntity(failed);
                dto.setProductoNombre(product.getProducto());
                dto.setServicioNombre(product.getServicio());
                return dto;
            }
            log.warn("Resultado incierto en sendTx para operationId={}: {}", tx.getId(), ex.getMessage());
            GestoPagoTransaction unknown = stateService.markUnknown(
                    tx.getId(), null, "Sin respuesta concluyente de GestoPago; pendiente de confirmacion");
            PaymentTransactionResponse dto = PaymentTransactionResponse.fromEntity(unknown);
            dto.setProductoNombre(product.getProducto());
            dto.setServicioNombre(product.getServicio());
            return dto;
        }
    }

    public PaymentTransactionResponse consultarPago(PaymentConsultaRequest request, Long authenticatedUserId) {
        return get(request.getOperationId(), authenticatedUserId);
    }

    public PaymentTransactionResponse get(UUID operationId, Long authenticatedUserId) {
        GestoPagoTransaction tx = stateService.getOwned(operationId, authenticatedUserId);
        return enrichWithProduct(PaymentTransactionResponse.fromEntity(tx));
    }

    public List<PaymentTransactionResponse> listarHistorial(Long authenticatedUserId) {
        return transactionRepository.findByUsuarioIdOrderByCreatedAtDesc(authenticatedUserId)
                .stream()
                .map(tx -> enrichWithProduct(PaymentTransactionResponse.fromEntity(tx)))
                .toList();
    }

    private void notifyPurchaseOutcome(Cliente cliente, GestoPagoProduct product, GestoPagoTransaction tx) {
        if (emailNotificationService == null || cliente == null || cliente.getCorreo() == null || tx == null) {
            return;
        }
        String nombreCompleto = java.util.stream.Stream.of(
                        cliente.getNombre(),
                        cliente.getSegundoNombre(),
                        cliente.getApellidoPaterno(),
                        cliente.getApellidoMaterno())
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .collect(java.util.stream.Collectors.joining(" "));
        String productoDesc = product != null
                ? ((product.getServicio() != null ? product.getServicio() + " - " : "") + product.getProducto())
                : "Producto GestoPago #" + tx.getIdProducto();
        String leyenda = (tx.getLegend() != null && !tx.getLegend().isBlank())
                ? tx.getLegend().trim()
                : (product != null && product.getLegend() != null ? product.getLegend().trim() : null);

        if (tx.getEstado() == GestoPagoTransactionStatus.SUCCEEDED) {
            emailNotificationService.sendPurchaseSucceededEmail(
                    cliente.getCorreo(),
                    nombreCompleto,
                    productoDesc,
                    tx.getMonto(),
                    tx.getUpc(),
                    tx.getProviderAuthorization(),
                    tx.getPin(),
                    tx.getCompletedAt(),
                    leyenda);
        } else if (tx.getEstado() == GestoPagoTransactionStatus.FAILED) {
            emailNotificationService.sendPurchaseFailedEmail(
                    cliente.getCorreo(),
                    nombreCompleto,
                    productoDesc,
                    tx.getMonto(),
                    tx.getUpc(),
                    tx.getProviderCode(),
                    tx.getProviderMessage(),
                    tx.getCompletedAt(),
                    leyenda);
        }
    }

    private PaymentTransactionResponse enrichWithProduct(PaymentTransactionResponse res) {
        if (res != null) {
            if (GestoPagoTxXmlParser.isIpValidationFailure(res.getProviderCode(), res.getProviderMessage())) {
                res.setProviderCode(GestoPagoTxXmlParser.IP_BLOCKED_CODE);
                res.setProviderMessage(GestoPagoTxXmlParser.IP_BLOCKED_MESSAGE);
            }
            if (res.getIdProducto() != null) {
                productRepository.findById(res.getIdProducto()).ifPresent(p -> {
                    res.setProductoNombre(p.getProducto());
                    res.setServicioNombre(p.getServicio());
                    if ((res.getLegend() == null || res.getLegend().isBlank())
                            && p.getLegend() != null && !p.getLegend().isBlank()) {
                        res.setLegend(p.getLegend().trim());
                    }
                });
            }
        }
        return res;
    }

    @Scheduled(fixedDelayString = "${gestopago.confirmation.fixed-delay-ms:30000}")
    public void reconcileUnknownTransactions() {
        transactionRepository.findIdsReadyForConfirmation(RECONCILABLE, LocalDateTime.now())
                .stream().limit(100).forEach(this::reconcileOne);
    }

    private void reconcileOne(UUID operationId) {
        try {
            stateService.claimForConfirmation(operationId).ifPresent(tx -> {
                try {
                    GestoPagoTxResponse response = GestoPagoTxXmlParser.normalizeResponse(
                            gatewayService.confirmTx(tx.getPayloadJson()));
                    if (response.isConfirmedAsApplied()) {
                        stateService.markSucceeded(operationId, response);
                    } else if (response.isConfirmedAsNotApplied()) {
                        stateService.markFailed(operationId, response);
                    } else {
                        stateService.postponeConfirmation(operationId,
                                "confirmTx aun no devuelve resultado concluyente: " + response.getTexto());
                    }
                } catch (Exception ex) {
                    stateService.postponeConfirmation(operationId,
                            "No fue posible consultar confirmTx: " + ex.getClass().getSimpleName());
                }
            });
        } catch (Exception ex) {
            log.error("Error conciliando operationId={}", operationId, ex);
        }
    }

    @SneakyThrows
    private String buildSendPayloadJson(GestoPagoTransaction tx, String horaLocal) {
        boolean servicePayment = tx.getTipoFront() != null && tx.getTipoFront() != 1;
        return objectMapper.writeValueAsString(GestoPagoSendTxPayload.builder()
                .idProducto(tx.getIdProducto())
                .idServicio(tx.getIdServicio())
                .telefono(tx.getTelefono())
                .horaLocal(horaLocal)
                .referencia(servicePayment ? tx.getReferencia() : null)
                .montoPago(servicePayment ? tx.getMonto() : null)
                .upc(tx.getUpc())
                .unidad(tx.getUnidad())
                .build());
    }

    private String generateUniqueUpc() {
        String upc;
        do {
            String time = Long.toString(System.currentTimeMillis(), 36).toUpperCase();
            String random = RandomStringUtils.random(5, 0, 0, true, true, null, SECURE_RANDOM).toUpperCase();
            upc = (time + random);
            if (upc.length() > 15) upc = upc.substring(upc.length() - 15);
        } while (transactionRepository.existsByUpc(upc));
        return upc;
    }
}