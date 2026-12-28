package com.bulkmate.dev;

import com.bulkmate.commitments.CommitmentDtos.JoinRequest;
import com.bulkmate.commitments.CommitmentService;
import com.bulkmate.groups.BuyingGroup;
import com.bulkmate.groups.GroupDtos.CreateGroupRequest;
import com.bulkmate.groups.GroupService;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.identity.Role;
import com.bulkmate.identity.User;
import com.bulkmate.identity.UserRepository;
import com.bulkmate.suppliers.Supplier;
import com.bulkmate.suppliers.SupplierDtos.*;
import com.bulkmate.suppliers.SupplierService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Demo data for local development only (profile "dev" and bulkmate.dev.seed=true). Creates verified demo accounts that all share a publicly
 * documented password, one product with a store listing, an open group and a few commitments. Idempotent.
 */
@Component
@Profile("dev")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "bulkmate.dev", name = "seed", havingValue = "true")
public class DevSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DevSeeder.class);
    public static final String DEMO_PASSWORD = "DevPassword-123";
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JdbcTemplate jdbc;
    private final GroupService groups;
    private final CommitmentService commitments;
    private final SupplierService suppliers;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Override
    public void run(ApplicationArguments args) {
        if (users.findByEmail("organizer@demo.bulkmate.local").isPresent()) return;
        tx.executeWithoutResult(s -> seed());
        log.info("Dev seed created. Demo accounts: admin@/organizer@/supplier@/alice@/bob@demo.bulkmate.local, password '{}'", DEMO_PASSWORD);
    }

    private void seed() {
        User admin = user("admin", EnumSet.of(Role.ADMIN, Role.SUPER_ADMIN, Role.CUSTOMER));
        User organizer = user("organizer", EnumSet.of(Role.CUSTOMER, Role.GROUP_ORGANIZER));
        User supplierUser = user("supplier", EnumSet.of(Role.CUSTOMER));
        User alice = user("alice", EnumSet.of(Role.CUSTOMER)), bob = user("bob", EnumSet.of(Role.CUSTOMER));

        UUID product = UUID.randomUUID(), variant = UUID.randomUUID();
        jdbc.update("INSERT INTO products (id, name, family_key, brand, brand_key, description) VALUES (?, 'Demo Basmati Rice 25kg', 'demo-basmati-rice', 'DemoMill', 'demomill', 'Demo product seeded for local development')", product);
        jdbc.update("INSERT INTO product_variants (id, product_id, name, variant_key, measure_value, measure_unit) VALUES (?, ?, '25kg bag', '25kg', 25, 'kg')", variant, product);
        jdbc.update("INSERT INTO product_listings (id, product_id, variant_id, provider_code, store_host, canonical_url, source_url, title, advertised_price, currency, extraction_source, extraction_confidence, extracted_at) "
                + "VALUES (?, ?, ?, 'GENERIC', 'demo-shop.example', 'https://demo-shop.example/basmati-25kg', 'https://demo-shop.example/basmati-25kg', 'Demo Basmati Rice 25kg', 40.0000, 'USD', 'SEED', 1.0, now())", UUID.randomUUID(), product, variant);

        AuthenticatedUser adminP = principal(admin);
        var supplier = suppliers.register(principal(supplierUser), new SupplierRequest("Demo Wholesale Ltd", "Demo Contact", supplierUser.getEmail(), null, "RW", "Kigali"));
        suppliers.setStatus(adminP.id(), supplier.id(), Supplier.Status.ACTIVE);
        suppliers.setIntegrationMode(adminP.id(), supplier.id(), Supplier.IntegrationMode.SIMULATED);
        suppliers.addListing(supplierUser.getId(), new ListingRequest(variant, "DEMO-RICE-25", 10, 7));

        var group = groups.create(principal(organizer), new CreateGroupRequest("Demo: Basmati rice 25kg", "Seeded demo group", variant, null, 100, 2, null, 20, "bag", "USD",
                BuyingGroup.LockPolicy.ON_TARGET, Instant.now(clock).plus(Duration.ofDays(14)), 48, BuyingGroup.FulfillmentType.PICKUP, "Kigali Hub, KG 7 Ave", null, "RW",
                new BigDecimal("25.00"), List.of(new TierRequest(1, new BigDecimal("36.00")), new TierRequest(50, new BigDecimal("32.00")), new TierRequest(100, new BigDecimal("28.50"))), true));
        commitments.join(principal(alice), group.id(), new JoinRequest(12, null), "seed-alice-0001");
        commitments.join(principal(bob), group.id(), new JoinRequest(8, null), "seed-bob-00001");
    }

    private User user(String name, Set<Role> roles) {
        User u = new User();
        u.setEmail(name + "@demo.bulkmate.local");
        u.setPasswordHash(encoder.encode(DEMO_PASSWORD));
        u.setDisplayName("Demo " + name);
        u.setCountryCode("RW");
        u.setEmailVerified(true);
        u.getRoles().addAll(roles);
        return users.saveAndFlush(u);
    }

    private static AuthenticatedUser principal(User u) {
        return new AuthenticatedUser(u.getId(), u.getEmail(), Set.copyOf(u.getRoles()), true);
    }
}
