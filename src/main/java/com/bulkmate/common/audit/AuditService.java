package com.bulkmate.common.audit;

import com.bulkmate.common.web.ClientIp;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuditService {
    private final AuditLogRepository repo;

    /** Joins the caller's transaction: the entry is committed or rolled back with the business change. */
    @Transactional
    public void record(UUID actor, String action, String entityType, Object entityId, Map<String, Object> details) {
        write(actor, action, entityType, entityId, details);
    }

    /** Own transaction: survives a rollback of the caller (failed logins, rejected requests). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordIndependent(UUID actor, String action, String entityType, Object entityId, Map<String, Object> details) {
        write(actor, action, entityType, entityId, details);
    }

    private void write(UUID actor, String action, String entityType, Object entityId, Map<String, Object> details) {
        AuditLog l = new AuditLog();
        l.setActorId(actor);
        l.setAction(action);
        l.setEntityType(entityType);
        l.setEntityId(entityId == null ? null : entityId.toString());
        l.setDetails(details == null ? Map.of() : details);
        l.setIpAddress(ClientIp.current());
        repo.save(l);
    }
}
