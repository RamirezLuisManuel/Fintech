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
 * Servicio centralizado de correos transaccionales sobre HTTPS (puerto 443).
 * Soporta en orden de prioridad:
 *  1) Google Apps Script HTTPS Webhook (MAIL_WEBHOOK_URL) — envío directo desde tu Gmail sin bloqueo SMTP ni bloqueo de Brevo.
 *  2) Brevo API REST (BREVO_API_KEY) — respaldo transaccional HTTPS.
 *  3) SMTP local (JavaMailSender) — solo desarrollo local.
 */
@Service
@Slf4j
public class EmailNotificationService {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Value("${mail.webhook.url:}")
    private String mailWebhookUrl;

    @Value("${mail.webhook.secret:}")
    private String mailWebhookSecret;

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
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /**
     * Envía código de verificación de 6 dígitos de forma síncrona para confirmar que el correo existe.
     */
    public void sendEmailVerificationCode(String recipientEmail, String code) {
        String subject = "Tu código de verificación (" + code + ") — Fintech GestoPago";
        String bodyHtml =
                "<p style=\"margin:0 0 14px 0;color:#334155;font-size:15px;line-height:1.6;\">"
                        + "Recibimos una solicitud para verificar tu dirección de correo electrónico y continuar con la apertura de tu cuenta digital en <strong>Fintech GestoPago</strong>."
                        + "</p>"
                        + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"margin:22px 0;\">"
                        + "<tr><td align=\"center\" style=\"background:#F8FAFC;border:2px dashed #CBD5E1;border-radius:14px;padding:24px 16px;\">"
                        + "<div style=\"font-size:11px;font-weight:700;letter-spacing:1.6px;text-transform:uppercase;color:#64748B;margin-bottom:8px;\">Código de Verificación</div>"
                        + "<div style=\"font-size:36px;font-weight:800;letter-spacing:10px;color:#0F172A;font-family:'Courier New',Courier,monospace;\">" + escapeHtml(code) + "</div>"
                        + "<div style=\"font-size:12px;color:#64748B;margin-top:10px;\">Válido durante <strong>10 minutos</strong></div>"
                        + "</td></tr></table>"
                        + buildCalloutBox(
                        "#EFF6FF", "#BFDBFE", "#1E40AF",
                        "Por tu seguridad, nunca compartas este código con nadie. Nuestro equipo jamás te lo solicitará por teléfono o mensaje."
                );

        String html = buildEmailShell(
                "VERIFICACIÓN DE CORREO",
                "#1E3A8A",
                "#0F172A",
                "Confirma tu correo electrónico",
                "Un paso rápido para proteger tu nueva cuenta digital",
                bodyHtml
        );
        String text = "Tu código de verificación de correo para Fintech GestoPago es: " + code
                + "\nEste código expira en 10 minutos. No lo compartas con nadie.";
        sendEmail(recipientEmail, subject, html, text, true);
    }

    /**
     * Notificación asíncrona de apertura de cuenta digital ($0.00 MXN inicial).
     */
    public void sendAccountOpenedEmail(String recipientEmail, String nombreCompleto, String numeroCuenta) {
        String safeName = (nombreCompleto != null && !nombreCompleto.isBlank()) ? nombreCompleto : "Cliente";
        String subject = "¡Bienvenido(a) a Fintech GestoPago! — Cuenta Digital Activa";

        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Titular de la Cuenta", safeName);
        rows.put("Número de Cuenta", numeroCuenta);
        rows.put("Saldo Inicial", "$0.00 MXN");
        rows.put("Estado de la Cuenta", "Activa");
        rows.put("Fecha de Apertura", LocalDateTime.now().format(DATE_FMT));

        String bodyHtml =
                "<p style=\"margin:0 0 14px 0;color:#334155;font-size:15px;line-height:1.6;\">"
                        + "Hola <strong>" + escapeHtml(safeName) + "</strong>, te damos la bienvenida a <strong>Fintech GestoPago</strong>. "
                        + "Tu cuenta digital ha sido aperturada exitosamente y ya está lista para operar."
                        + "</p>"
                        + buildHighlightBanner("#ECFDF5", "#A7F3D0", "#065F46", "NÚMERO DE CUENTA ASIGNADO", numeroCuenta)
                        + buildSummaryTable(rows)
                        + buildCalloutBox(
                        "#F8FAFC", "#E2E8F0", "#334155",
                        "<strong>Recomendaciones de seguridad:</strong> Configura Google Authenticator (2FA) con tu clave secreta y resguarda tu PIN de 4 dígitos para autorizar tus pagos."
                );

        String html = buildEmailShell(
                "CUENTA ACTIVA",
                "#166534",
                "#064E3B",
                "¡Tu cuenta digital está lista!",
                "Apertura completada exitosamente",
                bodyHtml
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
        sendPurchaseSucceededEmail(recipientEmail, nombreCompleto, productoNombre, monto, upc, authorization, pinDigital, fecha, null);
    }

    public void sendPurchaseSucceededEmail(
            String recipientEmail,
            String nombreCompleto,
            String productoNombre,
            BigDecimal monto,
            String upc,
            String authorization,
            String pinDigital,
            LocalDateTime fecha,
            String leyendaProducto) {
        String safeName = (nombreCompleto != null && !nombreCompleto.isBlank()) ? nombreCompleto : "Cliente";
        String montoFmt = formatMxn(monto);
        String fechaFmt = (fecha != null ? fecha : LocalDateTime.now()).format(DATE_FMT);

        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Producto / Servicio", productoNombre);
        rows.put("Estado", "Aprobada (Código 01)");
        rows.put("Folio UPC", upc != null ? upc : "N/A");
        if (authorization != null && !authorization.isBlank() && !"-1".equals(authorization)) {
            rows.put("Autorización Carrier", authorization);
        }
        rows.put("Fecha y Hora", fechaFmt);

        StringBuilder body = new StringBuilder();
        body.append("<p style=\"margin:0 0 14px 0;color:#334155;font-size:15px;line-height:1.6;\">")
                .append("Hola <strong>").append(escapeHtml(safeName)).append("</strong>, tu operación en <strong>Fintech GestoPago</strong> fue aprobada y aplicada correctamente.")
                .append("</p>")
                .append(buildHighlightBanner("#ECFDF5", "#A7F3D0", "#065F46", "IMPORTE PAGADO", montoFmt));

        if (pinDigital != null && !pinDigital.isBlank()) {
            body.append(buildHighlightBanner("#EFF6FF", "#BFDBFE", "#1E3A8A", "PIN / CÓDIGO DIGITAL", pinDigital));
        }

        body.append(buildSummaryTable(rows));
        if (leyendaProducto != null && !leyendaProducto.isBlank()) {
            body.append(buildCalloutBox(
                    "#F8FAFC", "#94A3B8", "#334155",
                    "<strong>Leyenda del producto:</strong> " + escapeHtml(leyendaProducto.trim())
            ));
        }
        body.append(buildCalloutBox(
                "#F0FDF4", "#BBF7D0", "#166534",
                "Conserva este comprobante para cualquier aclaración. También puedes consultarlo en cualquier momento desde tu Historial de Compras."
        ));

        String subject = "Comprobante de Compra Exitosa (" + montoFmt + ") — Fintech GestoPago";
        String html = buildEmailShell(
                "COMPRA APROBADA",
                "#15803D",
                "#14532D",
                "Comprobante de Pago",
                productoNombre,
                body.toString()
        );
        String text = "Compra exitosa en Fintech GestoPago: " + productoNombre
                + " por " + montoFmt + ". Folio UPC: " + upc
                + (leyendaProducto != null && !leyendaProducto.isBlank() ? "\nLeyenda del producto: " + leyendaProducto.trim() : "");
        sendAsync(recipientEmail, subject, html, text);
    }

    /**
     * Notificación asíncrona de compra rechazada o saldo insuficiente.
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
        sendPurchaseFailedEmail(recipientEmail, nombreCompleto, productoNombre, monto, upc, providerCode, providerMessage, fecha, null);
    }

    public void sendPurchaseFailedEmail(
            String recipientEmail,
            String nombreCompleto,
            String productoNombre,
            BigDecimal monto,
            String upc,
            String providerCode,
            String providerMessage,
            LocalDateTime fecha,
            String leyendaProducto) {
        String safeName = (nombreCompleto != null && !nombreCompleto.isBlank()) ? nombreCompleto : "Cliente";
        String montoFmt = formatMxn(monto);
        String fechaFmt = (fecha != null ? fecha : LocalDateTime.now()).format(DATE_FMT);
        boolean isInsufficientFunds = "SALDO_INSUFICIENTE".equalsIgnoreCase(providerCode)
                || (providerMessage != null && providerMessage.toLowerCase(Locale.ROOT).contains("saldo"));

        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Producto / Servicio", productoNombre);
        rows.put("Importe Solicitado", montoFmt);
        rows.put("Estado", isInsufficientFunds ? "Rechazada por Saldo Insuficiente" : "Rechazada");
        rows.put("Causa / Código", isInsufficientFunds ? "Saldo insuficiente" : (providerCode != null ? providerCode : "Rechazada"));
        rows.put("Motivo", providerMessage != null ? providerMessage : "Operación rechazada por el proveedor");
        if (upc != null && !upc.isBlank() && !"N/A".equalsIgnoreCase(upc)) {
            rows.put("Folio UPC", upc);
        }
        rows.put("Fecha y Hora", fechaFmt);

        StringBuilder bodyHtml = new StringBuilder();
        bodyHtml.append("<p style=\"margin:0 0 14px 0;color:#334155;font-size:15px;line-height:1.6;\">")
                .append("Hola <strong>").append(escapeHtml(safeName)).append("</strong>, te informamos que tu intento de compra no pudo completarse.")
                .append("</p>")
                .append(buildHighlightBanner(
                        "#FEF2F2", "#FECACA", "#991B1B",
                        isInsufficientFunds ? "SALDO INSUFICIENTE" : "SIN CARGO DEFINITIVO",
                        isInsufficientFunds ? montoFmt + " — Fondea tu tarjeta" : montoFmt + " — Saldo liberado"))
                .append(buildSummaryTable(rows));

        if (leyendaProducto != null && !leyendaProducto.isBlank()) {
            bodyHtml.append(buildCalloutBox(
                    "#F8FAFC", "#94A3B8", "#334155",
                    "<strong>Leyenda del producto:</strong> " + escapeHtml(leyendaProducto.trim())
            ));
        }

        bodyHtml.append(buildCalloutBox(
                "#FFFBEB", "#FDE68A", "#92400E",
                isInsufficientFunds
                        ? "<strong>Saldo insuficiente:</strong> Tu cuenta no cuenta con fondos suficientes para cubrir esta compra. No se realizó ningún cargo."
                        : "<strong>Tu dinero está seguro:</strong> No se realizó ningún cobro definitivo y el monto retenido fue reintegrado automáticamente a tu saldo disponible."
        ));

        String subject = isInsufficientFunds
                ? "Aviso de Compra Rechazada por Saldo Insuficiente — Fintech GestoPago"
                : "Aviso de Compra Rechazada — Fintech GestoPago";
        String html = buildEmailShell(
                isInsufficientFunds ? "SALDO INSUFICIENTE" : "COMPRA RECHAZADA",
                "#B91C1C",
                "#7F1D1D",
                isInsufficientFunds ? "Saldo insuficiente para operar" : "Operación no completada",
                productoNombre,
                bodyHtml.toString()
        );
        String text = (isInsufficientFunds ? "Compra rechazada por saldo insuficiente" : "Compra rechazada")
                + " en Fintech GestoPago: " + productoNombre
                + " por " + montoFmt + ". Motivo: " + providerMessage
                + (leyendaProducto != null && !leyendaProducto.isBlank() ? "\nLeyenda del producto: " + leyendaProducto.trim() : "");
        sendAsync(recipientEmail, subject, html, text);
    }

    public void sendPlainEmail(String recipientEmail, String subject, String text) {
        String html = buildEmailShell(
                "NOTIFICACIÓN",
                "#1E3A8A",
                "#0F172A",
                subject,
                "Aviso de seguridad de Fintech GestoPago",
                "<p style=\"margin:0;color:#334155;font-size:15px;line-height:1.7;white-space:pre-line;\">"
                        + escapeHtml(text) + "</p>"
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

        // 1) Prioridad 1: Google Apps Script HTTPS Webhook (usa tu propio Gmail por puerto 443 sin bloqueos)
        if (mailWebhookUrl != null && !mailWebhookUrl.isBlank()) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("secret", mailWebhookSecret != null ? mailWebhookSecret.trim() : "");
                payload.put("to", recipientEmail.trim());
                payload.put("subject", subject);
                payload.put("html", html);
                payload.put("text", text);
                payload.put("senderName", senderName);

                String jsonBody = objectMapper.writeValueAsString(payload);
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(mailWebhookUrl.trim()))
                        .timeout(Duration.ofSeconds(18))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                String respBody = response.body() != null ? response.body() : "";
                if (response.statusCode() >= 200 && response.statusCode() < 300
                        && !respBody.toLowerCase(Locale.ROOT).contains("\"ok\":false")) {
                    log.info("Correo enviado exitosamente via Webhook HTTPS a {} ({})", recipientEmail, subject);
                    return;
                }
                log.error("Mail Webhook devolvio HTTP {}: {}", response.statusCode(), respBody);
                if (throwOnError) {
                    throw new IllegalStateException("No fue posible enviar el correo de verificacion via Webhook (HTTP " + response.statusCode() + ").");
                }
                return;
            } catch (Exception ex) {
                log.error("Error enviando correo via Webhook HTTPS a {}: {}", recipientEmail, ex.getMessage());
                if (throwOnError) {
                    throw new IllegalStateException("Error de comunicacion al enviar el correo de verificacion.", ex);
                }
                return;
            }
        }

        // 2) Prioridad 2: Brevo API REST (HTTPS puerto 443)
        if (brevoApiKey != null && !brevoApiKey.isBlank()) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("sender", Map.of("name", senderName, "email", senderEmail.trim()));
                payload.put("replyTo", Map.of("name", senderName, "email", senderEmail.trim()));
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

        // 3) Respaldo SMTP solo para entorno local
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
            throw new IllegalStateException("El servicio de correo no esta configurado en el servidor.");
        }
    }

    private String buildEmailShell(
            String badgeLabel,
            String accentColor,
            String darkColor,
            String headerTitle,
            String headerSubtitle,
            String bodyHtml) {
        return "<!DOCTYPE html><html lang=\"es\"><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\"></head>"
                + "<body style=\"margin:0;padding:0;background-color:#F1F5F9;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Arial,sans-serif;color:#0F172A;\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"background-color:#F1F5F9;padding:28px 12px;\">"
                + "<tr><td align=\"center\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"max-width:580px;background-color:#FFFFFF;border-radius:18px;overflow:hidden;border:1px solid #E2E8F0;box-shadow:0 8px 24px rgba(15,23,42,0.06);\">"
                // Header
                + "<tr><td style=\"background:linear-gradient(135deg," + accentColor + " 0%," + darkColor + " 100%);background-color:" + darkColor + ";padding:28px 30px;color:#FFFFFF;\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\"><tr>"
                + "<td style=\"vertical-align:middle;\">"
                + "<span style=\"display:inline-block;background:rgba(255,255,255,0.16);border:1px solid rgba(255,255,255,0.28);color:#FFFFFF;font-size:10.5px;font-weight:700;letter-spacing:1.3px;padding:4px 10px;border-radius:999px;text-transform:uppercase;\">"
                + escapeHtml(badgeLabel) + "</span>"
                + "</td>"
                + "<td align=\"right\" style=\"vertical-align:middle;font-size:12px;font-weight:700;letter-spacing:0.6px;opacity:0.9;\">Fintech GestoPago</td>"
                + "</tr></table>"
                + "<h1 style=\"margin:16px 0 4px 0;font-size:23px;font-weight:800;line-height:1.25;color:#FFFFFF;\">" + escapeHtml(headerTitle) + "</h1>"
                + "<p style=\"margin:0;font-size:13.5px;color:rgba(255,255,255,0.86);line-height:1.4;\">" + escapeHtml(headerSubtitle) + "</p>"
                + "</td></tr>"
                // Body
                + "<tr><td style=\"padding:28px 30px 22px 30px;\">"
                + bodyHtml
                + "</td></tr>"
                // Footer con aviso de privacidad y contacto (cumplimiento anti-spam / transaccional)
                + "<tr><td style=\"padding:18px 30px 24px 30px;background-color:#F8FAFC;border-top:1px solid #E2E8F0;text-align:center;\">"
                + "<p style=\"margin:0 0 6px 0;font-size:12px;font-weight:700;color:#334155;\">Fintech GestoPago — Plataforma de Servicios Digitales</p>"
                + "<p style=\"margin:0 0 8px 0;font-size:11.5px;color:#64748B;line-height:1.5;\">"
                + "Recibiste este correo transaccional porque solicitaste una verificación o realizaste una operación en nuestra aplicación."
                + "</p>"
                + "<p style=\"margin:0;font-size:11px;color:#94A3B8;line-height:1.5;\">"
                + "Aviso de privacidad: tus datos se utilizan exclusivamente para operar tu cuenta y emitir comprobantes. "
                + "Soporte y contacto: " + escapeHtml(senderEmail)
                + "</p>"
                + "</td></tr>"
                + "</table>"
                + "</td></tr></table></body></html>";
    }

    private String buildHighlightBanner(String bg, String border, String textColor, String label, String value) {
        return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"margin:18px 0;\">"
                + "<tr><td style=\"background:" + bg + ";border:1px solid " + border + ";border-radius:12px;padding:16px 18px;text-align:center;\">"
                + "<div style=\"font-size:10.5px;font-weight:700;letter-spacing:1.2px;text-transform:uppercase;color:" + textColor + ";opacity:0.85;margin-bottom:4px;\">"
                + escapeHtml(label) + "</div>"
                + "<div style=\"font-size:22px;font-weight:800;color:" + textColor + ";letter-spacing:0.5px;font-family:'Courier New',Courier,monospace;\">"
                + escapeHtml(value) + "</div>"
                + "</td></tr></table>";
    }

    private String buildCalloutBox(String bg, String border, String textColor, String htmlMessage) {
        return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"margin-top:18px;\">"
                + "<tr><td style=\"background:" + bg + ";border-left:4px solid " + border + ";border-radius:8px;padding:12px 16px;font-size:12.5px;line-height:1.55;color:" + textColor + ";\">"
                + htmlMessage
                + "</td></tr></table>";
    }

    private String buildSummaryTable(Map<String, String> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"margin:16px 0;border:1px solid #E2E8F0;border-radius:12px;overflow:hidden;border-collapse:separate;\">");
        int i = 0;
        int total = rows.size();
        for (Map.Entry<String, String> e : rows.entrySet()) {
            String rowBg = (i % 2 == 0) ? "#FFFFFF" : "#F8FAFC";
            String borderBottom = (i < total - 1) ? "border-bottom:1px solid #E2E8F0;" : "";
            sb.append("<tr style=\"background-color:").append(rowBg).append(";\">")
                    .append("<td style=\"padding:11px 14px;font-size:13px;color:#64748B;").append(borderBottom).append("\">")
                    .append(escapeHtml(e.getKey()))
                    .append("</td>")
                    .append("<td align=\"right\" style=\"padding:11px 14px;font-size:13px;font-weight:700;color:#0F172A;").append(borderBottom).append("\">")
                    .append(escapeHtml(e.getValue()))
                    .append("</td></tr>");
            i++;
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
