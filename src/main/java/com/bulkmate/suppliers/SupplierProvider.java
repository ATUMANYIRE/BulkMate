package com.bulkmate.suppliers;

/** Boundary to how a supplier actually fulfils a purchase order. No real supplier/retailer API is implemented; see MANUAL and SIMULATED. */
public interface SupplierProvider {
    Supplier.IntegrationMode mode();

    Result submit(PurchaseOrder po);

    /**
     * True when {@link #submit} performs real work (an outside call). Such submissions run from the outbox, with no transaction open,
     * so a slow supplier can never hold the group lock. MANUAL only records that a human must confirm, so it stays inline.
     */
    default boolean deferred() {
        return false;
    }

    enum State { AWAITING_SUPPLIER_CONFIRMATION, PURCHASED, FAILED }

    record Result(State state, Integer purchasedQuantity, String reference, String failureReason) {
        public static Result awaiting() {
            return new Result(State.AWAITING_SUPPLIER_CONFIRMATION, null, null, null);
        }
    }
}
