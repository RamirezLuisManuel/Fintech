package com.proyecto.servicios.service;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaymentEmailService {

    private final JavaMailSender mailSender;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EmailNotificationService emailNotificationService;

    @Value("${spring.mail.username:no-reply@fintech.local}")
    private String from;

    @Value("${payments.otp.expiration-minutes:5}")
    private int expirationMinutes;

    public void sendOtp(String recipient, String code) {
        String subject = "Codigo de autorizacion de pago";
        String body = "Tu codigo para autorizar el pago es: " + code
                + "\n\nEl codigo expira en " + expirationMinutes
                + " minutos. Si no solicitaste este pago, no lo compartas.";
        if (emailNotificationService != null) {
            emailNotificationService.sendPlainEmail(recipient, subject, body);
            return;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(recipient);
        message.setSubject(subject);
        message.setText(body);
        mailSender.send(message);
    }
}
