package com.bulkmate.common;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.bulkmate.common.mail.SmtpEmailSender;
import org.junit.jupiter.api.Test;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

class SmtpEmailSenderTest {
    @Test
    void sendsRealAddressesAndSkipsUnroutableOnes() {
        JavaMailSender mail = mock(JavaMailSender.class);
        SmtpEmailSender sender = new SmtpEmailSender(mail);
        sender.deliver("aline@demo.bulkmate.local", "s", "b");
        verifyNoInteractions(mail);
        sender.deliver("someone@example.com", "s", "b");
        verify(mail).send(any(SimpleMailMessage.class));
    }
}
