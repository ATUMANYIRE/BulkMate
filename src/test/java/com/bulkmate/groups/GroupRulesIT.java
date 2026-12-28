package com.bulkmate.groups;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Validation, permissions, idempotency, concurrency and the supplier-quote gate. */
class GroupRulesIT extends FlowSupport {

    private Res create(TestUser u, Map<String, Object> body) {
        return api.post(u, "/api/v1/groups", body);
    }

    @Test
    void groupCreation_rejectsInvalidInput() {
        TestUser org = api.registerVerified("organizer");
        UUID v = variant();
        record Case(String name, java.util.function.Consumer<Map<String, Object>> mutate, int status, String code) {}
        List<Case> cases = List.of(
                new Case("higher quantity costs more per unit", b -> b.put("tiers", List.of(Map.of("minQuantity", 1, "unitPrice", "5.00"), Map.of("minQuantity", 10, "unitPrice", "9.00"))), 400, "INVALID_TIERS"),
                new Case("first tier must start at 1", b -> b.put("tiers", List.of(Map.of("minQuantity", 5, "unitPrice", "5.00"))), 400, "INVALID_TIERS"),
                new Case("tier quantities must increase", b -> b.put("tiers", List.of(Map.of("minQuantity", 1, "unitPrice", "5.00"), Map.of("minQuantity", 1, "unitPrice", "4.00"))), 400, "INVALID_TIERS"),
                new Case("zero price", b -> b.put("tiers", List.of(Map.of("minQuantity", 1, "unitPrice", "0.00"))), 400, "VALIDATION_FAILED"),
                new Case("deadline in the past", b -> b.put("deadline", java.time.Instant.parse("2020-01-01T00:00:00Z").toString()), 400, "INVALID_DEADLINE"),
                new Case("deadline beyond max duration", b -> b.put("deadline", clock.instant().plus(Duration.ofDays(400)).toString()), 400, "INVALID_DEADLINE"),
                new Case("max below target", b -> b.put("maxQuantity", 5), 400, "INVALID_MAX_QUANTITY"),
                new Case("pickup without location", b -> b.remove("pickupLocation"), 400, "PICKUP_LOCATION_REQUIRED"),
                new Case("currency not supported", b -> b.put("currency", "XXX"), 400, "UNSUPPORTED_CURRENCY"),
                new Case("not a currency", b -> b.put("currency", "ZZZ"), 400, "INVALID_CURRENCY"),
                new Case("target zero", b -> b.put("targetQuantity", 0), 400, "VALIDATION_FAILED"),
                new Case("title blank", b -> b.put("title", " "), 400, "VALIDATION_FAILED"),
                new Case("unknown variant", b -> b.put("variantId", UUID.randomUUID()), 404, "NOT_FOUND"));
        for (Case c : cases) {
            Map<String, Object> body = groupBody(v, 20);
            c.mutate().accept(body);
            Res r = create(org, body);
            assertThat(r.status()).as(c.name() + ": " + r.raw()).isEqualTo(c.status());
            assertThat(r.str("code")).as(c.name()).isEqualTo(c.code());
        }
        assertThat(create(null, groupBody(v, 20)).status()).as("anonymous").isEqualTo(401);
        TestUser unverified = api.register("unverified");
        assertThat(create(unverified, groupBody(v, 20)).str("code")).isEqualTo("EMAIL_NOT_VERIFIED");
        assertThat(create(org, groupBody(v, 20)).status()).as("the valid baseline still works").isEqualTo(201);
    }

    @Test
    void earlierBookers_hearAboutNewBookings_butTheJoinerDoesNotHearAboutThemselves() {
        TestUser org = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        UUID g = openGroup(org, variant(), 50);
        joined(a, g, 5);
        joined(b, g, 7);
        String sql = "SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'PARTICIPANT_JOINED'";
        assertThat(count(sql, a.id)).as("alice hears about bob").isEqualTo(1);
        assertThat(count(sql, b.id)).isZero();
        assertThat(count(sql, org.id)).as("organiser hears about both").isEqualTo(2);
        assertThat(api.get(a, "/api/v1/notifications").json().findValuesAsText("body")).anyMatch(x -> x.contains("38 still needed"));
    }

    @Test
    void joiningRules_limitsDuplicatesAndAddresses() {
        TestUser org = api.registerVerified("organizer"), a = api.registerVerified("alice"), b = api.registerVerified("bob");
        Map<String, Object> body = groupBody(variant(), 30);
        body.put("maxQuantity", 30);
        body.put("maxQuantityPerUser", 20);
        body.put("lockPolicy", "AT_DEADLINE");
        UUID g = openGroup(org, body);

        assertThat(join(a, g, 0).status()).isEqualTo(400);
        assertThat(join(a, g, 21).str("code")).isEqualTo("QUANTITY_EXCEEDS_PER_USER_LIMIT");
        UUID ca = joined(a, g, 20);
        assertThat(join(a, g, 1).str("code")).as("one live commitment per user").isEqualTo("ALREADY_COMMITTED");
        assertThat(join(b, g, 11).str("code")).isEqualTo("GROUP_FULL");
        assertThat(api.patch(a, "/api/v1/commitments/" + ca, Map.of("quantity", 25)).str("code")).isEqualTo("QUANTITY_EXCEEDS_PER_USER_LIMIT");
        assertThat(join(b, g, 10).status()).isEqualTo(201);
        assertThat(api.patch(b, "/api/v1/commitments/" + ca, Map.of("quantity", 5)).status()).as("someone else's commitment").isEqualTo(404);
        assertThat(api.delete(b, "/api/v1/commitments/" + ca).status()).isEqualTo(404);
        assertThat(group(g).json().path("committedQuantity").asInt()).isEqualTo(30);

        // delivery groups need an address, which is copied (snapshot) onto the commitment
        Map<String, Object> delivery = groupBody(variant(), 50);
        delivery.put("fulfillmentType", "DELIVERY");
        delivery.remove("pickupLocation");
        delivery.put("lockPolicy", "AT_DEADLINE");
        UUID dg = openGroup(org, delivery);
        assertThat(join(a, dg, 2).str("code")).isEqualTo("ADDRESS_REQUIRED");
        Res addr = api.post(a, "/api/v1/users/me/addresses", Map.of("recipientName", "Alice A", "line1", "KG 1 Ave", "city", "Kigali", "countryCode", "RW"));
        assertThat(addr.status()).as(addr.raw()).isEqualTo(201);
        Res ok = api.post(a, "/api/v1/groups/" + dg + "/commitments", Map.of("quantity", 2, "addressId", addr.id()));
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
        assertThat(ok.json().at("/deliveryAddress/city").asText()).isEqualTo("Kigali");
        assertThat(api.post(b, "/api/v1/groups/" + dg + "/commitments", Map.of("quantity", 2, "addressId", addr.id())).status()).as("another user's address").isEqualTo(404);
    }

    @Test
    void idempotencyKeys_preventDoubleJoins_evenWhenRequestsRace() throws Exception {
        TestUser org = api.registerVerified("organizer"), a = api.registerVerified("alice");
        Map<String, Object> body = groupBody(variant(), 100);
        body.put("lockPolicy", "AT_DEADLINE");
        UUID g = openGroup(org, body);
        String path = "/api/v1/groups/" + g + "/commitments";

        Res one = api.post(a, path, Map.of("quantity", 3), "key-" + UUID.randomUUID());
        assertThat(one.status()).isEqualTo(201);
        String key = "key-" + UUID.randomUUID();
        Res first = api.post(a, "/api/v1/groups/" + openGroup(org, groupBody(variant(), 100)) + "/commitments", Map.of("quantity", 4), key);
        assertThat(first.status()).isEqualTo(201);

        // same key, different request body -> refused
        TestUser c = api.registerVerified("carol");
        UUID g2 = openGroup(org, body);
        String k2 = "key-" + UUID.randomUUID();
        Res r1 = api.post(c, "/api/v1/groups/" + g2 + "/commitments", Map.of("quantity", 4), k2);
        Res replay = api.post(c, "/api/v1/groups/" + g2 + "/commitments", Map.of("quantity", 4), k2);
        assertThat(replay.status()).isEqualTo(r1.status());
        assertThat(replay.id()).as("replayed, not repeated").isEqualTo(r1.id());
        Res reused = api.post(c, "/api/v1/groups/" + g2 + "/commitments", Map.of("quantity", 9), k2);
        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.str("code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(api.post(c, "/api/v1/groups/" + g2 + "/commitments", Map.of("quantity", 4), "short").str("code")).isEqualTo("INVALID_IDEMPOTENCY_KEY");

        // five simultaneous submissions of the same request: exactly one commitment is created
        TestUser d = api.registerVerified("dave");
        String k3 = "key-" + UUID.randomUUID();
        d.token();
        List<Res> results = parallel(5, i -> api.post(d, "/api/v1/groups/" + g2 + "/commitments", Map.of("quantity", 6), k3));
        assertThat(results).allMatch(r -> r.status() == 201, "all replies are the same 201");
        assertThat(results.stream().map(Res::id).distinct().count()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM commitments WHERE group_id = ? AND user_id = ?", g2, d.id)).isEqualTo(1);
        assertThat(group(g2).json().path("committedQuantity").asInt()).isEqualTo(10);
    }

    @Test
    void concurrentJoins_neverExceedTheGroupLimit_andCountsStayExact() throws Exception {
        TestUser org = api.registerVerified("organizer");
        Map<String, Object> body = groupBody(variant(), 50);
        body.put("maxQuantity", 50);
        body.put("lockPolicy", "AT_DEADLINE");
        UUID g = openGroup(org, body);
        List<TestUser> users = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            TestUser u = api.registerVerified("racer" + i);
            u.token();
            users.add(u);
        }
        List<Res> results = parallel(20, i -> join(users.get(i), g, 5));
        long created = results.stream().filter(r -> r.status() == 201).count();
        long full = results.stream().filter(r -> r.status() == 409 && "GROUP_FULL".equals(r.str("code"))).count();
        assertThat(created).as("50 / 5 = exactly ten fit").isEqualTo(10);
        assertThat(full).isEqualTo(10);
        Res res = group(g);
        assertThat(res.json().path("committedQuantity").asInt()).isEqualTo(50);
        assertThat(res.json().path("participantCount").asInt()).isEqualTo(10);
        assertThat(count("SELECT COALESCE(SUM(quantity), 0) FROM commitments WHERE group_id = ? AND status = 'ACTIVE'", g)).isEqualTo(50);
        assertThat(res.str("status")).isEqualTo("TARGET_REACHED");
    }

    @Test
    void concurrentJoinsAtTheTarget_lockExactlyOnce_andAskEachParticipantOnce() throws Exception {
        TestUser org = api.registerVerified("organizer");
        UUID g = openGroup(org, variant(), 40);
        List<TestUser> users = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            TestUser u = api.registerVerified("racer" + i);
            u.token();
            users.add(u);
        }
        List<Res> results = parallel(8, i -> join(users.get(i), g, 5));       // 8 x 5 = 40 = target
        assertThat(results).allMatch(r -> r.status() == 201, "everyone fits");
        assertThat(groupStatus(g)).isEqualTo("PAYMENT_PENDING");
        assertThat(count("SELECT count(*) FROM payment_intents WHERE group_id = ?", g)).isEqualTo(8);
        assertThat(count("SELECT count(DISTINCT commitment_id) FROM payment_intents WHERE group_id = ?", g)).isEqualTo(8);
    }

    @Test
    void permissions_organizerParticipantsAdminsAndOutsiders() {
        TestUser admin = admin(), org = api.registerVerified("organizer"), a = api.registerVerified("alice"), x = api.registerVerified("outsider");
        Map<String, Object> body = groupBody(variant(), 100);
        body.put("lockPolicy", "AT_DEADLINE");
        UUID g = openGroup(org, body);
        joined(a, g, 5);

        assertThat(api.get(org, "/api/v1/groups/" + g + "/participants").json().at("/0/displayName").asText()).isEqualTo("alice Tester");
        assertThat(api.get(a, "/api/v1/groups/" + g + "/participants").status()).as("participants do not see each other").isEqualTo(403);
        assertThat(api.get(x, "/api/v1/groups/" + g + "/participants").status()).isEqualTo(403);
        assertThat(api.get("/api/v1/groups/" + g + "/participants").status()).isEqualTo(401);
        assertThat(api.get("/api/v1/groups/" + g).json().has("participants")).as("public view exposes counts, not people").isFalse();

        assertThat(api.patch(x, "/api/v1/groups/" + g, Map.of("title", "hijack")).status()).isEqualTo(403);
        assertThat(api.patch(org, "/api/v1/groups/" + g, Map.of("title", "Renamed by organizer")).str("title")).isEqualTo("Renamed by organizer");
        assertThat(api.patch(org, "/api/v1/groups/" + g, Map.of("tiers", List.of(Map.of("minQuantity", 1, "unitPrice", "1.00")))).str("code")).as("tiers frozen once published").isEqualTo("TIERS_LOCKED");
        String later = clock.instant().plus(Duration.ofDays(20)).toString();
        assertThat(api.patch(org, "/api/v1/groups/" + g, Map.of("deadline", later)).status()).isEqualTo(200);
        assertThat(api.patch(org, "/api/v1/groups/" + g, Map.of("deadline", clock.instant().plus(Duration.ofDays(2)).toString())).str("code")).as("deadline can only be extended").isEqualTo("INVALID_DEADLINE");
        assertThat(api.post(x, "/api/v1/groups/" + g + "/cancel", Map.of()).status()).isEqualTo(403);
        assertThat(api.post(a, "/api/v1/groups/" + g + "/cancel", Map.of()).status()).isEqualTo(403);
        assertThat(api.get(x, "/api/v1/groups/" + g + "/orders").status()).as("order list is for the people running the group").isEqualTo(404);

        // admin endpoints
        assertThat(api.get(a, "/api/v1/admin/users").status()).isEqualTo(403);
        assertThat(api.get("/api/v1/admin/users").status()).isEqualTo(401);
        assertThat(api.get(admin, "/api/v1/admin/users?q=outsider").json().path("totalElements").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(api.get(admin, "/api/v1/admin/analytics/overview").status()).isEqualTo(200);

        // organizer cancels before lock: everyone's commitment is cancelled, nothing was ever requested of them
        Res c = api.post(org, "/api/v1/groups/" + g + "/cancel", Map.of("reason", "changed my mind"));
        assertThat(c.str("status")).isEqualTo("CANCELLED");
        assertThat(c.str("failureReason")).isEqualTo("changed my mind");
        assertThat(count("SELECT count(*) FROM commitments WHERE group_id = ? AND status = 'CANCELLED'", g)).isEqualTo(1);
        assertThat(join(x, g, 1).status()).isEqualTo(409);
    }

    @Test
    void searchAndDiscovery_publicListing_filters_sorting() {
        TestUser org = api.registerVerified("organizer");
        UUID v = variant();
        Map<String, Object> body = groupBody(v, 100);
        body.put("title", "Zebra-unique-" + UUID.randomUUID().toString().substring(0, 6));
        UUID open = openGroup(org, body);
        Map<String, Object> draft = groupBody(v, 100);
        draft.put("title", "Draft-hidden-" + UUID.randomUUID().toString().substring(0, 6));
        draft.put("publish", false);
        openGroup(org, draft);

        String q = body.get("title").toString();
        Res found = api.get("/api/v1/groups?q=" + q);
        assertThat(found.json().path("totalElements").asInt()).isEqualTo(1);
        assertThat(found.json().at("/items/0/id").asText()).isEqualTo(open.toString());
        assertThat(api.get("/api/v1/groups?q=Draft-hidden").json().path("totalElements").asInt()).as("anonymous never sees drafts").isZero();
        assertThat(api.get(org, "/api/v1/groups?q=Draft-hidden").json().path("totalElements").asInt()).as("organizer sees own drafts").isEqualTo(1);
        assertThat(api.get("/api/v1/groups?q=" + q + "&status=FAILED").json().path("totalElements").asInt()).isZero();
        assertThat(api.get("/api/v1/groups?q=" + q + "&status=OPEN&fulfillmentType=PICKUP&currency=usd&variantId=" + v).json().path("totalElements").asInt()).isEqualTo(1);
        assertThat(api.get("/api/v1/groups?q=%25").json().path("totalElements").asInt()).as("LIKE wildcards are escaped").isZero();
        assertThat(api.get("/api/v1/groups?sort=passwordHash,asc").status()).as("sorting is whitelisted").isEqualTo(400);
        assertThat(api.get("/api/v1/groups?sort=deadline,asc&size=500").json().path("size").asInt()).as("page size is capped").isEqualTo(100);

        Res g = group(open);
        assertThat(g.json().at("/tiers/0/source").asText()).isEqualTo("ESTIMATED");
        assertThat(g.json().path("progressPercent").asInt()).isZero();
        assertThat(api.get("/api/v1/groups/" + open + "/price-tiers").json().size()).isEqualTo(3);
        Res prog = api.get("/api/v1/groups/" + open + "/progress");
        assertThat(prog.json().path("remainingToTarget").asInt()).isEqualTo(100);
        assertThat(prog.json().at("/nextTier/minQuantity").asInt()).isEqualTo(50);
        assertThat(api.get("/api/v1/groups/" + UUID.randomUUID()).status()).isEqualTo(404);
        assertThat(api.get("/api/v1/groups/not-a-uuid").status()).isEqualTo(400);
    }

    @Test
    void supplierQuoteGate_groupCannotLockWithoutAnAcceptedQuote_whenRequired() {
        TestUser admin = admin(), sup = superAdmin(), org = api.registerVerified("organizer"), a = api.registerVerified("alice");
        UUID v = variant();
        setSetting(sup, "pricing.require_supplier_quote", "true");
        try {
            UUID g = openGroup(org, v, 10);
            assertThat(group(g).json().path("awaitingSupplierQuote").asBoolean()).isTrue();
            UUID c = joined(a, g, 10);
            assertThat(groupStatus(g)).as("target met but cannot lock yet").isEqualTo("TARGET_REACHED");
            assertThat(count("SELECT count(*) FROM payment_intents WHERE group_id = ?", g)).as("nobody asked to pay").isZero();
            assertThat(api.post(org, "/api/v1/groups/" + g + "/lock", null).str("code")).isEqualTo("CANNOT_LOCK_YET");

            // quotes: rules
            Supplier pending = pendingSupplier(v);
            assertThat(quote(pending, g, "0", "1", "9.00").status()).as("supplier not yet approved").isEqualTo(403);
            Supplier s = activeSupplier(admin, v, "MANUAL");
            assertThat(quote(s, g, "0", "1", "9.00", "5", "9.50").str("code")).as("cheaper tiers cannot cost more").isEqualTo("INVALID_TIERS");
            TestUser noListing = api.registerVerified("nolisting");
            api.post(noListing, "/api/v1/suppliers/register", Map.of("businessName", "NoListing Ltd", "contactEmail", noListing.email));
            jdbc.update("UPDATE suppliers SET status = 'ACTIVE' WHERE user_id = ?", noListing.id);
            assertThat(quote(new Supplier(noListing, null), g, "0", "1", "9.00").str("code")).isEqualTo("SUPPLIER_LISTING_REQUIRED");
            Res expired = api.post(s.user(), "/api/v1/groups/" + g + "/quotes", Map.of("validUntil", clock.instant().minusSeconds(60).toString(), "tiers", List.of(Map.of("minQuantity", 1, "unitPrice", "9.00"))));
            assertThat(expired.str("code")).isEqualTo("INVALID_VALID_UNTIL");

            Res q1 = quote(s, g, "0", "1", "9.00");
            Res q2 = quote(s, g, "0", "1", "8.00");
            assertThat(q1.status()).isEqualTo(201);
            assertThat(api.get(org, "/api/v1/groups/" + g + "/quotes").json().findValuesAsText("status")).as("a newer quote replaces the supplier's older one").contains("WITHDRAWN", "SUBMITTED");
            assertThat(api.get(a, "/api/v1/groups/" + g + "/quotes").status()).as("quotes are not public").isEqualTo(404);
            assertThat(api.post(org, "/api/v1/groups/" + g + "/quotes/" + q1.id() + "/accept", null).str("code")).isEqualTo("QUOTE_NOT_AVAILABLE");

            Res locked = api.post(org, "/api/v1/groups/" + g + "/quotes/" + q2.id() + "/accept", null);
            assertThat(locked.status()).as(locked.raw()).isEqualTo(200);
            assertThat(locked.str("status")).as("accepting the quote releases the lock").isEqualTo("PAYMENT_PENDING");
            assertThat(at(commitment(a, c), "/cost/unitPrice")).isEqualByComparingTo("8.00");
            assertThat(count("SELECT count(*) FROM supplier_quotes WHERE group_id = ? AND status = 'ACCEPTED'", g)).isEqualTo(1);
        } finally {
            setSetting(sup, "pricing.require_supplier_quote", "false");
        }
    }

    @Test
    void gateAtDeadline_failsTheGroupWhenNoQuoteWasEverAccepted() {
        TestUser sup = superAdmin(), org = api.registerVerified("organizer"), a = api.registerVerified("alice");
        setSetting(sup, "pricing.require_supplier_quote", "true");
        try {
            UUID g = openGroup(org, variant(), 10);
            UUID c = joined(a, g, 10);
            clock.advance(Duration.ofDays(11));
            lifecycle.processDeadlines();
            Res res = group(g);
            assertThat(res.str("status")).isEqualTo("FAILED");
            assertThat(res.str("failureReason")).isEqualTo("NO_SUPPLIER_QUOTE");
            assertThat(commitment(a, c).str("status")).isEqualTo("CANCELLED");
        } finally {
            setSetting(sup, "pricing.require_supplier_quote", "false");
        }
    }

    @Test
    void adminControls_settingsRolesSuspension() {
        TestUser admin = admin(), sup = superAdmin(), victim = api.registerVerified("victim");
        assertThat(api.put(admin, "/api/v1/admin/settings/platform.fee.percent", Map.of("value", "4.00")).status()).as("admins cannot change settings").isEqualTo(403);
        assertThat(api.put(sup, "/api/v1/admin/settings/platform.fee.percent", Map.of("value", "-1")).str("code")).isEqualTo("INVALID_SETTING");
        assertThat(api.put(sup, "/api/v1/admin/settings/no.such.key", Map.of("value", "1")).status()).isEqualTo(404);
        assertThat(api.get(admin, "/api/v1/admin/settings").json().findValuesAsText("key")).contains("platform.fee.percent");

        assertThat(api.put(admin, "/api/v1/admin/users/" + victim.id + "/roles", Map.of("roles", List.of("ADMIN"))).status()).as("only a super admin grants admin").isEqualTo(403);
        Res granted = api.put(sup, "/api/v1/admin/users/" + victim.id + "/roles", Map.of("roles", List.of("ADMIN")));
        assertThat(granted.status()).as(granted.raw()).isEqualTo(200);
        assertThat(api.get(victim, "/api/v1/admin/users").status()).as("new role applies at once").isEqualTo(200);
        assertThat(api.put(sup, "/api/v1/admin/users/" + victim.id + "/roles", Map.of("roles", List.of("CUSTOMER"))).status()).isEqualTo(200);
        assertThat(api.get(victim, "/api/v1/admin/users").status()).as("revoked role applies at once").isEqualTo(403);

        assertThat(api.post(admin, "/api/v1/admin/users/" + admin.id + "/suspend", Map.of()).str("code")).isEqualTo("CANNOT_MODIFY_SELF");
        assertThat(api.get(victim, "/api/v1/users/me").status()).isEqualTo(200);
        assertThat(api.post(admin, "/api/v1/admin/users/" + victim.id + "/suspend", Map.of("reason", "abuse")).str("status")).isEqualTo("SUSPENDED");
        assertThat(api.get(victim, "/api/v1/users/me").status()).as("a suspended user's token stops working immediately").isEqualTo(401);
        assertThat(api.post(admin, "/api/v1/admin/users/" + victim.id + "/activate", null).str("status")).isEqualTo("ACTIVE");
        assertThat(count("SELECT count(*) FROM audit_logs WHERE action = 'USER_ROLES_CHANGED' AND entity_id = ?", victim.id.toString())).isGreaterThanOrEqualTo(2);
    }

    // ---- helpers --------------------------------------------------------------------------------------------------------

    private Supplier pendingSupplier(UUID variant) {
        TestUser u = api.registerVerified("pending");
        Res r = api.post(u, "/api/v1/suppliers/register", Map.of("businessName", "Pending Ltd", "contactEmail", u.email));
        api.post(u, "/api/v1/suppliers/me/listings", Map.of("variantId", variant));
        return new Supplier(u, r.id());
    }

    private List<Res> parallel(int n, java.util.function.IntFunction<Res> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n), go = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            Callable<Res> c = () -> {
                ready.countDown();
                go.await();
                return task.apply(idx);
            };
            fs.add(pool.submit(c));
        }
        ready.await();
        go.countDown();
        List<Res> out = new ArrayList<>();
        for (Future<Res> f : fs) out.add(f.get());
        pool.shutdown();
        return out;
    }
}
