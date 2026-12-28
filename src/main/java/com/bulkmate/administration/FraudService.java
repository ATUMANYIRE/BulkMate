package com.bulkmate.administration;

import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class FraudService {
    private static final Logger log = LoggerFactory.getLogger(FraudService.class);
    private final FraudFlagRepository flags;

    @Transactional(propagation = Propagation.MANDATORY)
    public FraudFlag flag(UUID userId, UUID groupId, UUID intentId, String reason, String severity) {
        FraudFlag f = new FraudFlag();
        f.setUserId(userId);
        f.setGroupId(groupId);
        f.setPaymentIntentId(intentId);
        f.setReason(reason.length() > 300 ? reason.substring(0, 300) : reason);
        f.setSeverity(severity);
        log.warn("Fraud flag raised: severity={} group={} intent={} reason={}", severity, groupId, intentId, reason);
        return flags.save(f);
    }
}
