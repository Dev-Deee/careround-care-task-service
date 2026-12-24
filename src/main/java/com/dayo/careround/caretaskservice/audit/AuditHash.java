package com.dayo.careround.caretaskservice.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;

final class AuditHash {

    private AuditHash() {
    }

    /** SHA-256 over every column. Each value carries its length, so text cannot move from one field into the next unnoticed. */
    static String of(AuditEntry e) {
        StringBuilder all = new StringBuilder();
        // Microseconds, as Postgres stores them: a finer time would not hash the same once read back.
        for (Object value : new Object[]{e.getSeq(), ChronoUnit.MICROS.between(java.time.Instant.EPOCH, e.getTimestamp()), e.getActorId(), e.getActorRole(),
                e.getAction(), e.getResourceType(), e.getResourceId(), e.getPatientId(), e.getWardContext(), e.getWardCheck(), e.getReason(),
                e.getPreviousHash()}) {
            if (value == null) {
                all.append("-;");
            } else {
                String text = value.toString();
                all.append(text.length()).append(':').append(text).append(';');
            }
        }
        if (e.getOccurredAt() != null) { // one field more, only in late entries
            String text = Long.toString(ChronoUnit.MICROS.between(java.time.Instant.EPOCH, e.getOccurredAt()));
            all.append(text.length()).append(':').append(text).append(';');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(all.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
