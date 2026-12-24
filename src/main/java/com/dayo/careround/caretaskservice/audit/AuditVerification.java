package com.dayo.careround.caretaskservice.audit;

/** checkpointsChecked is null when Kafka could not be read. Then, or when it is 0, only the chain itself was checked, and problem says so.
 * missedWaiting: entries of emergencies that are not in the chain yet. */
public record AuditVerification(boolean intact, long entriesChecked, Integer checkpointsChecked, Long firstMismatchSeq, String problem, long missedWaiting) {
}
