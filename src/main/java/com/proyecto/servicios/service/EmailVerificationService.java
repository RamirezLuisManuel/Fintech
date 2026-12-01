package com.proyecto.servicios.service;

import com.proyecto.servicios.repositorys.ClienteRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Gestiona el envío y validación de códigos de 6 dígitos para comprobar
 * que el correo electrónico ingresado en el registro realmente existe.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EmailVerificationService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String REDIS_CODE_PREFIX = "email_verify_code:";
    private static final String REDIS_VERIFIED_PREFIX = "email_verified:";
    private static final Duration CODE_TTL = Duration.ofMinutes(10);
    private static final Duration VERIFIED_TTL = Duration.ofMinutes(30);
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "^(?i)[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.(com|com\\.mx|mx|org|net|edu|gob)$");

    private final RedisTemplate<String, Object> redisTemplate;
    private final ClienteRepository clienteRepository;
    private final EmailNotificationService emailNotificationService;

    // Respaldo en memoria en caso de indisponibilidad puntual de Redis
    private final Map<String, ExpiringEntry> localCodes = new ConcurrentHashMap<>();
    private final Map<String, Instant> localVerified = new ConcurrentHashMap<>();

    public void sendVerificationCode(String rawCorreo) {
        String correo = normalizeEmail(rawCorreo);
        if (correo.isEmpty() || !EMAIL_PATTERN.matcher(correo).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ingresa un correo electrónico válido antes de solicitar el código.");
        }
        if (clienteRepository.existsByCorreo(correo)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Este correo electrónico ya se encuentra registrado.");
        }

        String code = String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
        storeCode(correo, code);
        try {
            emailNotificationService.sendEmailVerificationCode(correo, code);
        } catch (RuntimeException ex) {
            removeCode(correo);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "No se pudo enviar el código de verificación al correo proporcionado. Verifica que el correo sea correcto.");
        }
    }

    public void verifyCode(String rawCorreo, String rawCode) {
        String correo = normalizeEmail(rawCorreo);
        String code = rawCode != null ? rawCode.trim() : "";
        if (correo.isEmpty() || !code.matches("^\\d{6}$")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Ingresa el código numérico de 6 dígitos enviado a tu correo.");
        }

        String stored = getStoredCode(correo);
        if (stored == null || !stored.equals(code)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "El código de verificación es incorrecto o ha expirado.");
        }

        removeCode(correo);
        markVerified(correo);
    }

    public boolean isEmailVerified(String rawCorreo) {
        String correo = normalizeEmail(rawCorreo);
        if (correo.isEmpty()) return false;
        try {
            Object val = redisTemplate.opsForValue().get(REDIS_VERIFIED_PREFIX + correo);
            if ("true".equals(val != null ? val.toString() : null)) {
                return true;
            }
        } catch (Exception ex) {
            log.warn("Redis no disponible al consultar verificacion de correo: {}", ex.getMessage());
        }
        Instant exp = localVerified.get(correo);
        if (exp != null && exp.isAfter(Instant.now())) {
            return true;
        }
        localVerified.remove(correo);
        return false;
    }

    public void consumeVerification(String rawCorreo) {
        String correo = normalizeEmail(rawCorreo);
        if (correo.isEmpty()) return;
        localVerified.remove(correo);
        try {
            redisTemplate.delete(REDIS_VERIFIED_PREFIX + correo);
        } catch (Exception ignored) {
        }
    }

    private void storeCode(String correo, String code) {
        localCodes.put(correo, new ExpiringEntry(code, Instant.now().plus(CODE_TTL)));
        try {
            redisTemplate.opsForValue().set(REDIS_CODE_PREFIX + correo, code, CODE_TTL);
        } catch (Exception ex) {
            log.warn("Redis no disponible al guardar codigo de correo: {}", ex.getMessage());
        }
    }

    private String getStoredCode(String correo) {
        try {
            Object val = redisTemplate.opsForValue().get(REDIS_CODE_PREFIX + correo);
            if (val != null) return val.toString();
        } catch (Exception ex) {
            log.warn("Redis no disponible al leer codigo de correo: {}", ex.getMessage());
        }
        ExpiringEntry entry = localCodes.get(correo);
        if (entry != null && entry.expiresAt().isAfter(Instant.now())) {
            return entry.value();
        }
        localCodes.remove(correo);
        return null;
    }

    private void removeCode(String correo) {
        localCodes.remove(correo);
        try {
            redisTemplate.delete(REDIS_CODE_PREFIX + correo);
        } catch (Exception ignored) {
        }
    }

    private void markVerified(String correo) {
        localVerified.put(correo, Instant.now().plus(VERIFIED_TTL));
        try {
            redisTemplate.opsForValue().set(REDIS_VERIFIED_PREFIX + correo, "true", VERIFIED_TTL);
        } catch (Exception ex) {
            log.warn("Redis no disponible al marcar correo verificado: {}", ex.getMessage());
        }
    }

    private String normalizeEmail(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase();
    }

    private record ExpiringEntry(String value, Instant expiresAt) {}
}
