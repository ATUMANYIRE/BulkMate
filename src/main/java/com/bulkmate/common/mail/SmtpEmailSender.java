package com.bulkmate.common.mail;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnExpression("!'${spring.mail.host:}'.isEmpty()")
public class SmtpEmailSender implements EmailSender {
    private final JavaMailSender mail;

    @Async
    @Override
    public void send(String to, String subject, String body) {
        try {
            deliver(to, subject, body);
        } catch (Exception e) {
            log.error("E-mail delivery failed ({}): {}", subject, e.getClass().getSimpleName());
        }
    }

    @Override
    public void deliver(String to, String subject, String body) {
        if (to.endsWith(".local")) return; // reserved, never routable (demo accounts)
        SimpleMailMessage m = new SimpleMailMessage();
        m.setTo(to);
        m.setSubject(subject);
        m.setText(body);
        mail.send(m);
    }
}
