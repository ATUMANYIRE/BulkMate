package com.bulkmate.market;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DeliveryZoneIT extends FlowSupport {
    private Map<String, Object> zone(String code, String currency, Object fee) {
        return Map.of("countryCode", "rw", "code", code, "name", "Zone " + code, "currency", currency, "fee", fee);
    }

    @Test
    void adminManagesZones_publicSeesOnlyActiveOnesOfTheCountry() {
        TestUser admin = admin();
        TestUser alice = api.registerVerified("zone");
        assertThat(api.post(alice, "/api/v1/admin/delivery-zones", zone("KGL-1", "RWF", 1500)).status()).as("non-admin").isEqualTo(403);

        var created = api.post(admin, "/api/v1/admin/delivery-zones", zone("kgl-1", "RWF", 1500));
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        assertThat(created.str("code")).isEqualTo("KGL-1");
        assertThat(created.str("countryCode")).isEqualTo("RW");
        assertThat(api.post(admin, "/api/v1/admin/delivery-zones", zone("KGL-1", "RWF", 1)).status()).as("duplicate").isEqualTo(409);
        assertThat(api.post(admin, "/api/v1/admin/delivery-zones", zone("KGL-2", "RWF", 10.5)).status()).as("RWF has no minor units").isEqualTo(400);
        assertThat(api.post(admin, "/api/v1/admin/delivery-zones", zone("KGL-3", "ZZZ", 10)).status()).as("unknown currency").isEqualTo(400);
        assertThat(api.post(admin, "/api/v1/admin/delivery-zones", zone("KGL-4", "RWF", -1)).status()).as("negative fee").isEqualTo(400);

        assertThat(api.get("/api/v1/delivery-zones").json().findValuesAsText("code")).contains("KGL-1");
        var off = api.put(admin, "/api/v1/admin/delivery-zones/" + created.str("id"), Map.of("countryCode", "RW", "code", "KGL-1", "name", "Kigali", "currency", "RWF", "fee", 2000, "active", false));
        assertThat(off.status()).as(off.raw()).isEqualTo(200);
        assertThat(api.get("/api/v1/delivery-zones").json().findValuesAsText("code")).doesNotContain("KGL-1");
        assertThat(api.get("/api/v1/delivery-zones?country=UG").json()).isEmpty();
        assertThat(count("SELECT count(*) FROM audit_logs WHERE action IN ('DELIVERY_ZONE_CREATED','DELIVERY_ZONE_UPDATED')")).isEqualTo(2);
    }
}
