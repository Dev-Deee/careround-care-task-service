package com.dayo.careround.caretaskservice.audit;

import jakarta.persistence.criteria.Expression;
import com.dayo.careround.caretaskservice.dto.response.PageResponse;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** For admins: who saw or changed what, newest first. flagged=true is the review list of access outside the ward. */
@RestController
@RequestMapping("/api/v1/care-tasks/audit")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AuditController {

    private final AuditEntryRepository entries;
    private final AuditVerifier verifier;
    private final AuditMissedRepository missed;

    @GetMapping
    public ResponseEntity<PageResponse<AuditEntryResponse>> list(@RequestParam(defaultValue = "false") boolean flagged,
                                                                 @RequestParam(required = false) UUID patientId,
                                                                 @RequestParam(required = false) UUID actorId,
                                                                 @RequestParam(required = false) Instant from,
                                                                 @RequestParam(required = false) Instant to,
                                                                 @RequestParam(defaultValue = "0") int page,
                                                                 @RequestParam(defaultValue = "20") int size) {
        var found = entries.findAll((root, query, cb) -> {
            List<Predicate> all = new ArrayList<>();
            if (flagged) all.add(root.get("wardCheck").in(WardCheck.OUT_OF_WARD, WardCheck.WARD_UNKNOWN));
            if (patientId != null) all.add(cb.equal(root.get("patientId"), patientId));
            if (actorId != null) all.add(cb.equal(root.get("actorId"), actorId));
            Expression<Instant> happened = cb.coalesce(root.get("occurredAt"), root.get("timestamp")); // a late entry is found under its own time
            if (from != null) all.add(cb.greaterThanOrEqualTo(happened, from));
            if (to != null) all.add(cb.lessThan(happened, to));
            return cb.and(all.toArray(Predicate[]::new));
        }, PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, 100), Sort.by(Sort.Direction.DESC, "seq")));
        return ResponseEntity.ok(PageResponse.of(found, AuditEntryResponse::of));
    }

    /** Emergencies and work of the system that went ahead although their entry could not be written; the ones not yet in the chain first. */
    @GetMapping("/missed")
    public ResponseEntity<PageResponse<AuditMissedResponse>> missed(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(PageResponse.of(missed.all(PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, 100))), AuditMissedResponse::of));
    }

    @GetMapping("/verify")
    public ResponseEntity<AuditVerification> verify() {
        return ResponseEntity.ok(verifier.verify());
    }
}
