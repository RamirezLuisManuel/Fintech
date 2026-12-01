package com.proyecto.servicios.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.NumberFormat;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Servicio centralizado de correos transaccionales usando Brevo API REST (HTTPS puerto 443).
 * Evita el bloqueo de puertos SMTP (25/465/587) en Render Free y cuenta con respaldo SMTP local.
 */
@Service
@Slf4j
public class EmailNotificationService {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Value("${brevo.api-key:}")
    private String brevoApiKey;

    @Value("${brevo.sender-email:luismanuelrr254@gmail.com}")
    private String senderEmail;

    @Value("${brevo.sender-name:Fintech GestoPago}")
    private String senderName;

    @Value("${brevo.api-url:https://api.brevo.com/v3/smtp/email}")
    private String brevoApiUrl;

    public EmailNotificationService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Envía código de verificación de 6 dígitos de forma síncrona para confirmar que el correo existe.
     */
    public void sendEmailVerificationCode(String recipientEmail, String code) {
        String subject = "Código de verificación de correo — Fintech GestoPago";
        String html = buildEmailShell(
                "Verifica tu Correo Electrónico",
                "#0F172A",
                "<p>Para continuar con la apertura de tu cuenta digital, ingresa el siguiente código de verificación de 6 dígitos:</p>"
                        + "<div style=\"margin:22px 0;padding:18px;background:#F8FAFC;border:1px solid #E2E8F0;border-radius:12px;text-align:center;\">"
                        + "<span style=\"font-size:32px;font-weight:800;letter-spacing:8px;color:#0F172A;font-family:monospace;\">" + escapeHtml(code) + "</span>"
                        + "</div>"
                        + "<p style=\"color:#64748B;font-size:13px;\">Este código expira en <strong>10 minutos</strong>. Si no solicitaste este registro, ignora este mensaje.</p>"
        );
        String text = "Tu código de verificación de correo para Fintech GestoPago es: " + code
                + "\nExpira en 10 minutos.";
        sendEmail(recipientEmail, subject, html, text, true);
    }

    /**
     * Notificación asíncrona de apertura de cuenta digital ($0.00 MXN inicial).
     */
    public void sendAccountOpenedEmail(String recipientEmail, String nombreCompleto, String numeroCuenta) {
        String safeName = (nombreCompleto != null && !nombreCompleto.isBlank()) ? nombreCompleto : "Cliente";
        String subject = "¡Bienvenido(a) a Fintech GestoPago! — Cuenta Digital Aperturada";
        String html = buildEmailShell(
                "Apertura de Cuenta Exitosa",
                "#166534",
                "<p>Hola <strong>" + escapeHtml(safeName) + "</strong>,</p>"
                        + "<p>Tu cuenta digital en <strong>Fintech GestoPago</strong> fue creada correctamente y ya se encuentra activa.</p>"
                        + buildSummaryTable(Map.of(
                        "Titular", safeName,
                        "Número de Cuenta", numeroCuenta,
                        "Saldo Inicial", "$0.00 MXN",
                        "Fecha de Apertura", LocalDateTime.now().format(DATE_FMT)
                ))
                        + "<p style=\"color:#64748B;font-size:13px;\">Recuerda configurar Google Authenticator y resguardar tu PIN de 4 dígitos para autorizar tus operaciones.</p>"
        );
        String text = "Hola " + safeName + ", tu cuenta digital " + numeroCuenta
                + " en Fintech GestoPago fue aperturada con saldo inicial de $0.00 MXN.";
        sendAsync(recipientEmail, subject, html, text);
    }

    /**
     * Notificación asíncrona de compra exitosa.
     */
    public void sendPurchaseSucceededEmail(
            String recipientEmail,
            String nombreCompleto,
            String productoNombre,
            BigDecimal monto,
            String upc,
            String authorization,
            String pinDigital,
            LocalDateTime fecha) {
        String safeName = (nombreCompleto != null && !nombreCompleto.isBlank()) ? nombreCompleto : "Cliente";
        String montoFmt = formatMxn(monto);
        String fechaFmt = (fecha != null ? fecha : LocalDateTime.now()).format(DATE_FMT);
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Producto / Servicio", productoNombre);
        rows.put("Importe Pagado", montoFmt);
        rows.put("Estado", "Compra Exitosa (Código 01)");
        rows.put("Folio UPC", upc != null ? upc : "N/A");
        if (authorization != null && !authorization.isBlank() && !"-1".equals(authorization)) {
            rows.put("Autorización Carrier", authorization);
        }
        if (pinDigital != null && !pinDigital.isBlank()) {
            rows.put("PIN / Código Digital", pinDigital);
        }
        rows.put("Fecha y Hora", fechaFmt);

        String subject = "Comprobante de Compra Exitosa (" + montoFmt + ") — Fintech GestoPago";
        String html = buildEmailShell(
                "Compra Exitosa",
                "#166534",
                "<p>Hola <strong>" + escapeHtml(safeName) + "</strong>,</p>"
                        + "<p>Tu compra ante GestoPago fue aprobada y procesada correctamente:</p>"
                        + buildSummaryTable(rows)
        );
        String text = "Compra exitosa en Fintech GestoPago: " + productoNombre
                + " por " + montoFmt + ". Folio UPC: " + upc;
        sendAsync(recipientEmail, subject, html, text);
    }

    /**
     * Notificación asíncrona de compra rechazada.
     */
    public void sendPurchaseFailedEmail(
            String recipientEmail,
            String nombreCompleto,
            String productoNombre,
            BigDecimal monto,
            String upc,
            String providerCode,
            String providerMessage,
            LocalDateTime fecha) {
        String safeName = (nombreCompleto != null && !nombreCompleto.isBlank()) ? nombreCompleto : "Cliente";
        String montoFmt = formatMxn(monto);
        String fechaFmt = (fecha != null ? fecha : LocalDateTime.now()).format(DATE_FMT);
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Producto / Servicio", productoNombre);
        rows.put("Importe", montoFmt);
        rows.put("Estado", "Compra Rechazada");
        rows.put("Código de Error", providerCode != null ? providerCode : "N/A");
        rows.put("Motivo", providerMessage != null ? providerMessage : "Operación rechazada por el proveedor");
        rows.put("Folio UPC", upc != null ? upc : "N/A");
        rows.put("Fecha y Hora", fechaFmt);

        String subject = "Aviso de Compra Rechazada — Fintech GestoPago";
        String html = buildEmailShell(
                "Compra Rechazada",
                "#991B1B",
                "<p>Hola <strong>" + escapeHtml(safeName) + "</strong>,</p>"
                        + "<p>Tu intento de compra no pudo completarse. <strong>No se aplicó ningún cargo definitivo</strong> y tu saldo retenido fue liberado automáticamente.</p>"
                        + buildSummaryTable(rows)
        );
        String text = "Compra rechazada en Fintech GestoPago: " + productoNombre
                + " por " + montoFmt + ". Código: " + providerCode + " — " + providerMessage
                + ". Tu saldo fue liberado.";
        sendAsync(recipientEmail, subject, html, text);
    }

    public void sendPlainEmail(String recipientEmail, String subject, String text) {
        String html = buildEmailShell(
                subject,
                "#0F172A",
                "<p style=\"white-space:pre-line;\">" + escapeHtml(text) + "</p>"
        );
        sendEmail(recipientEmail, subject, html, text, false);
    }

    private void sendAsync(String recipientEmail, String subject, String html, String text) {
        if (recipientEmail == null || recipientEmail.isBlank()) return;
        CompletableFuture.runAsync(() -> {
            try {
                sendEmail(recipientEmail, subject, html, text, false);
            } catch (Exception ex) {
                log.warn("No se pudo enviar correo de notificacion a {}: {}", recipientEmail, ex.getMessage());
            }
        });
    }

    private void sendEmail(String recipientEmail, String subject, String html, String text, boolean throwOnError) {
        if (recipientEmail == null || recipientEmail.isBlank()) return;

        if (brevoApiKey != null && !brevoApiKey.isBlank()) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("sender", Map.of("name", senderName, "email", senderEmail));
                payload.put("to", List.of(Map.of("email", recipientEmail.trim())));
                payload.put("subject", subject);
                payload.put("htmlContent", html);
                payload.put("textContent", text);

                String jsonBody = objectMapper.writeValueAsString(payload);
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(brevoApiUrl))
                        .timeout(Duration.ofSeconds(15))
                        .header("api-key", brevoApiKey.trim())
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    log.info("Correo enviado exitosamente via Brevo API a {} ({})", recipientEmail, subject);
                    return;
                }
                log.error("Brevo API devolvio HTTP {}: {}", response.statusCode(), response.body());
                if (throwOnError) {
                    throw new IllegalStateException("No fue posible enviar el correo de verificacion via Brevo (HTTP " + response.statusCode() + ").");
                }
                return;
            } catch (Exception ex) {
                log.error("Error enviando correo via Brevo API a {}: {}", recipientEmail, ex.getMessage());
                if (throwOnError) {
                    throw new IllegalStateException("Error de comunicacion al enviar el correo de verificacion.", ex);
                }
                return;
            }
        }

        // Respaldo SMTP solo para entorno local si BREVO_API_KEY no esta configurada
        if (mailSender != null) {
            try {
                SimpleMailMessage msg = new SimpleMailMessage();
                msg.setFrom(senderEmail);
                msg.setTo(recipientEmail.trim());
                msg.setSubject(subject);
                msg.setText(text);
                mailSender.send(msg);
                log.info("Correo enviado via SMTP respaldo a {}", recipientEmail);
                return;
            } catch (Exception ex) {
                log.error("Error enviando correo via SMTP a {}: {}", recipientEmail, ex.getMessage());
                if (throwOnError) {
                    throw new IllegalStateException("No fue posible enviar el correo de verificacion.", ex);
                }
            }
        } else if (throwOnError) {
            throw new IllegalStateException("El servicio de correo (Brevo) no esta configurado en el servidor.");
        }
    }

    private String buildEmailShell(String headerTitle, String headerColor, String bodyHtml) {
        return "<!DOCTYPE html><html><body style=\"margin:0;padding:24px;background:#F1F5F9;font-family:Arial,Helvetica,sans-serif;color:#0F172A;\">"
                + "<div style=\"max-width:560px;margin:0 auto;background:#FFFFFF;border-radius:16px;overflow:hidden;border:1px solid #E2E8F0;\">"
                + "<div style=\"background:" + headerColor + ";padding:24px 28px;color:#FFFFFF;\">"
                + "<div style=\"font-size:12px;letter-spacing:1px;text-transform:uppercase;opacity:0.85;\">Fintech GestoPago</div>"
                + "<div style=\"font-size:21px;font-weight:700;margin-top:4px;\">" + escapeHtml(headerTitle) + "</div>"
                + "</div>"
                + "<div style=\"padding:24px 28px;font-size:14px;line-height:1.6;\">"
                + bodyHtml
                + "</div>"
                + "<div style=\"padding:14px 28px;background:#F8FAFC;border-top:1px solid #E2E8F0;font-size:11.5px;color:#64748B;text-align:center;\">"
                + "Este es un correo automático de Fintech GestoPago. Por favor no respondas a este mensaje."
                + "</div></div></body></html>";
    }

    private String buildSummaryTable(Map<String, String> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("<table style=\"width:100%;border-collapse:collapse;margin:16px 0;font-size:13.5px;\">");
        for (Map.Entry<String, String> e : rows.entrySet()) {
            sb.append("<tr>")
                    .append("<td style=\"padding:8px 0;color:#64748B;border-bottom:1px solid #F1F5F9;\">")
                    .append(escapeHtml(e.getKey()))
                    .append("</td>")
                    .append("<td style=\"padding:8px 0;text-align:right;font-weight:600;color:#0F172A;border-bottom:1px solid #F1F5F9;\">")
                    .append(escapeHtml(e.getValue()))
                    .append("</td></tr>");
        }
        sb.append("</table>");
        return sb.toString();
    }

    private String formatMxn(BigDecimal monto) {
        BigDecimal val = monto != null ? monto : BigDecimal.ZERO;
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.US);
        nf.setMinimumFractionDigits(2);
        nf.setMaximumFractionDigits(2);
        return "$" + nf.format(val) + " MXN";
    }

    private String escapeHtml(String input) {
        if (input == null) return "";
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
