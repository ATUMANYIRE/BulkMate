package com.bulkmate.dev;

import com.bulkmate.common.mail.EmailMessage;
import com.bulkmate.common.mail.SimulatedEmailSender;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** LOCAL DEVELOPMENT ONLY (bulkmate.dev.enabled=true; production start-up refuses that flag). Shows e-mails the simulated sender "sent". */
@RestController
@RequestMapping("/api/v1/dev")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "bulkmate.dev", name = "enabled", havingValue = "true")
@ConditionalOnBean(SimulatedEmailSender.class)
public class DevController {
    private final SimulatedEmailSender emails;

    @GetMapping("/emails")
    public List<EmailMessage> emails() {
        return emails.messages();
    }
}
