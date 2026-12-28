package com.bulkmate.payments;

import java.util.Set;

/** A provider that collects from a mobile-money wallet identified by phone number and network. */
public interface MobileMoneyProvider extends PaymentProvider {
    Set<String> networks();

    @Override
    default Set<String> supportedNetworks() {
        return networks();
    }

    @Override
    default boolean requiresPayerDetails() {
        return true;
    }

    enum AccountCheck { ACTIVE, NOT_FOUND, UNSUPPORTED }

    /** Provider-side check that the number holds an active wallet on {@code network}; most adapters can only answer UNSUPPORTED until approved. */
    default AccountCheck validateAccount(String msisdn, String network) {
        return AccountCheck.UNSUPPORTED;
    }
}
