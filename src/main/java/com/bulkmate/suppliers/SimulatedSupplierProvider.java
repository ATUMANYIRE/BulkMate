package com.bulkmate.suppliers;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** LOCAL DEVELOPMENT/TEST ONLY. Pretends to buy instantly; the outcome per group is scriptable. Contacts no one. */
@Component
@ConditionalOnProperty(prefix = "bulkmate.procurement", name = "simulated-supplier-enabled", havingValue = "true")
public class SimulatedSupplierProvider implements SupplierProvider {
    public enum Mode { SUCCESS, FAIL, SHORT_SUPPLY, /** the supplier's endpoint cannot be reached: the call throws, so the outbox retries it */ UNAVAILABLE }

    public record Script(Mode mode, int shortSupplyQuantity) {}

    private final Map<UUID, Script> scripts = new ConcurrentHashMap<>();

    public void script(UUID groupId, Mode mode, int shortSupplyQuantity) {
        scripts.put(groupId, new Script(mode, shortSupplyQuantity));
    }

    @Override
    public boolean deferred() {
        return true;
    }

    @Override
    public Supplier.IntegrationMode mode() {
        return Supplier.IntegrationMode.SIMULATED;
    }

    @Override
    public Result submit(PurchaseOrder po) {
        Script s = scripts.getOrDefault(po.getGroupId(), new Script(Mode.SUCCESS, 0));
        String ref = "SIM-PO-" + po.getId().toString().substring(0, 8);
        return switch (s.mode()) {
            case SUCCESS -> new Result(State.PURCHASED, po.getOrderedQuantity(), ref, null);
            case SHORT_SUPPLY -> new Result(State.PURCHASED, Math.min(s.shortSupplyQuantity(), po.getOrderedQuantity()), ref, null);
            case FAIL -> new Result(State.FAILED, null, null, "Simulated supplier could not fulfil the order");
            case UNAVAILABLE -> throw new IllegalStateException("Simulated supplier endpoint is unreachable");
        };
    }
}
