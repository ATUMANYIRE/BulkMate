package com.bulkmate.identity;

import com.bulkmate.common.config.BulkMateProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Creates the first SUPER_ADMIN from BOOTSTRAP_ADMIN_EMAIL / BOOTSTRAP_ADMIN_PASSWORD if none exists. No default credentials. */
@Slf4j
@Component
@RequiredArgsConstructor
public class BootstrapAdminRunner implements ApplicationRunner {
    private final BulkMateProperties props;
    private final UserRepository users;
    private final PasswordEncoder encoder;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String email = props.bootstrap().adminEmail();
        String pw = props.bootstrap().adminPassword();
        if (email.isBlank() || pw.isBlank() || users.superAdminExists()) return;
        if (pw.length() < 12) throw new IllegalStateException("BOOTSTRAP_ADMIN_PASSWORD must be at least 12 characters");
        User u = new User();
        u.setEmail(email.trim().toLowerCase());
        u.setPasswordHash(encoder.encode(pw));
        u.setDisplayName("Platform Admin");
        u.setEmailVerified(true);
        u.getRoles().addAll(java.util.List.of(Role.SUPER_ADMIN, Role.ADMIN, Role.CUSTOMER));
        users.save(u);
        log.info("Bootstrapped initial SUPER_ADMIN account");
    }
}
