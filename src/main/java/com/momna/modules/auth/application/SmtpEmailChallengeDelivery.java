package com.momna.modules.auth.application;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class SmtpEmailChallengeDelivery implements EmailChallengeDelivery {

    private static final String SUBJECT = "Momna — email verification";

    private final JavaMailSender mailSender;

    @Value("${momna.email.from}")
    private String from;

    @Override
    public void deliver(String email, String code) {
        SimpleMailMessage message = new SimpleMailMessage();

        message.setFrom(from);
        message.setTo(email);
        message.setSubject(SUBJECT);
        message.setText("""
                Hello!

                Your Momna verification code is: %s

                Enter this code in the app to verify your email address.

                If you did not request this code, you can ignore this email.
                """.formatted(code));

        mailSender.send(message);
    }
}
