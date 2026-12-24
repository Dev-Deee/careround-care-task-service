package com.dayo.careround.caretaskservice.audit;

import com.dayo.careround.caretaskservice.security.CareRoundPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Break the glass (PRD 7.2). Access to a patient of another ward is never refused for the ward alone, but the caller has to say
 * why, and it is recorded as flagged. Controllers call open/openWard first (after the role check, outside any transaction);
 * services record what they change with wrote(), inside their transaction.
 */
@Component
@RequiredArgsConstructor
public class PatientAccess {

    public static final String HEADER = "X-Access-Reason";
    public static final String ACTIVE_EMERGENCY = "ACTIVE_EMERGENCY";

    private static final String OPENED = PatientAccess.class.getName();
    private static final Duration COARSE = Duration.ofMinutes(15);

    private record Access(UUID ward, WardCheck check, String reason, boolean emergency) {}
    private record Seen(UUID actor, UUID ward, String kind) {}

    private final AuditLog auditLog;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final Map<Seen, Instant> seen = new ConcurrentHashMap<>();

    @Value("${app.break-glass.require-reason:true}")
    private boolean requireReason = true;

    /** Before anything is read or changed. ward null = it could not be found out: allowed without a reason, but flagged. */
    public void open(UUID patientId, UUID ward) {
        Access access = access(ward, stated());
        if (requireReason && access.check() == WardCheck.OUT_OF_WARD && access.reason() == null) throw new ReasonRequiredException();
        opened().put(patientId, access);
    }

    /** Declaring, stabilizing and looking up an emergency: never needs a reason, and goes ahead even if the audit log fails. */
    public void openForEmergency(UUID patientId, UUID ward) {
        Access access = access(ward, stated());
        opened().put(patientId, new Access(ward, access.check(), access.reason(), true));
    }

    /** Admitting a patient, one's own list of tasks: never needs a reason, still recorded. */
    public void openWithoutReason(UUID patientId, UUID ward) {
        opened().put(patientId, access(ward, stated()));
    }

    /** An emergency note while the emergency is active. Goes ahead even if the audit log fails. */
    public void openForActiveEmergency(UUID patientId, UUID ward) {
        Access access = access(ward, stated());
        boolean fill = access.check().flagged() && access.reason() == null;
        opened().put(patientId, new Access(ward, access.check(), fill ? ACTIVE_EMERGENCY : access.reason(), true));
    }

    /** A change, in the transaction that makes it. */
    public void wrote(String action, String resourceType, UUID resourceId, UUID patientId) {
        Access access = opened().get(patientId);
        // A request that did not open the patient is a programming mistake: it is shown for review, never hidden.
        if (access == null) access = principal() == null ? new Access(null, WardCheck.SYSTEM, null, false) : new Access(null, WardCheck.WARD_UNKNOWN, stated(), false);
        auditLog.add(entry(action, resourceType, resourceId, patientId, access), goesAhead(access));
    }

    /** Before the data is returned: every read outside the ward, and one entry per person, ward and kind every 15 minutes inside it. */
    public void read(String kind, UUID resourceId, UUID patientId) {
        Access access = opened().get(patientId);
        if (access == null) access = new Access(null, WardCheck.WARD_UNKNOWN, stated(), false);
        saveRead(kind, resourceId, patientId, access);
    }

    /** Something of a whole ward, such as a round. */
    public void openWard(UUID ward) {
        Access access = access(ward, stated());
        if (requireReason && access.check() == WardCheck.OUT_OF_WARD && access.reason() == null) throw new ReasonRequiredException();
    }

    public void wroteWard(String action, String resourceType, UUID resourceId, UUID ward) {
        Access access = access(ward, stated());
        auditLog.add(entry(action, resourceType, resourceId, null, access), goesAhead(access));
    }

    /** The list of a whole ward: one entry for the ward. */
    public void readWard(String kind, UUID ward) {
        openWard(ward);
        saveRead(kind, ward, null, access(ward, stated()));
    }

    private void saveRead(String kind, UUID resourceId, UUID patientId, Access access) {
        CareRoundPrincipal who = principal();
        Seen key = new Seen(who == null ? null : who.userId(), access.ward(), kind);
        boolean coarse = !access.check().flagged();
        Instant now = clock.instant();
        if (coarse) {
            Instant last = seen.get(key);
            if (last != null && now.isBefore(last.plus(COARSE))) return;
        }
        AuditEntry entry = coarse ? entry("VIEW_WARD", kind, null, null, access) : entry("VIEW", kind, resourceId, patientId, access);
        transactionTemplate.executeWithoutResult(tx -> auditLog.add(entry, access.emergency()));
        if (coarse) { // only once it is stored
            seen.values().removeIf(at -> !now.isBefore(at.plus(COARSE)));
            seen.put(key, now);
        }
    }

    // An emergency, and work nobody asked for in person: overdue tasks, a discharge event, tasks from a care plan. Refusing those
    // would leave a patient without an alert or a discharged one with open orders, and there is nobody to try again.
    private static boolean goesAhead(Access access) {
        return access.emergency() || access.check() == WardCheck.SYSTEM;
    }

    private Access access(UUID ward, String reason) {
        CareRoundPrincipal who = principal();
        WardCheck check = who == null ? WardCheck.SYSTEM : ward == null ? WardCheck.WARD_UNKNOWN
                : !"ADMIN".equals(who.role()) && ward.equals(who.assignedWardId()) ? WardCheck.IN_WARD : WardCheck.OUT_OF_WARD; // an admin has no ward, whatever the token says
        return new Access(ward, check, check.flagged() ? reason : null, false);
    }

    private static AuditEntry entry(String action, String resourceType, UUID resourceId, UUID patientId, Access access) {
        CareRoundPrincipal who = principal();
        AuditEntry e = new AuditEntry();
        e.setActorId(who == null ? null : who.userId());
        e.setActorRole(who == null ? "SYSTEM" : who.role());
        e.setAction(action);
        e.setResourceType(resourceType);
        e.setResourceId(resourceId);
        e.setPatientId(patientId);
        e.setWardContext(access.ward());
        e.setWardCheck(access.check());
        e.setReason(access.reason());
        return e;
    }

    // Too short or too long counts as missing.
    private static String stated() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request)) return null;
        String reason = request.getRequest().getHeader(HEADER);
        if (reason == null) return null;
        reason = reason.strip().replaceAll("\\p{Cntrl}", " ");
        return reason.length() < 5 || reason.length() > 500 ? null : reason;
    }

    private static CareRoundPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof CareRoundPrincipal p ? p : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, Access> opened() {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request == null) return new HashMap<>(); // timed jobs and events
        Map<UUID, Access> map = (Map<UUID, Access>) request.getAttribute(OPENED, RequestAttributes.SCOPE_REQUEST);
        if (map == null) request.setAttribute(OPENED, map = new HashMap<>(), RequestAttributes.SCOPE_REQUEST);
        return map;
    }
}
