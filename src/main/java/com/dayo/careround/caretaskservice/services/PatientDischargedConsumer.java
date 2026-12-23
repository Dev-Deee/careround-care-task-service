package com.dayo.careround.caretaskservice.services;

import java.time.Instant;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.util.UUID;

// PATIENT_DISCHARGED from patient-service. Failures propagate to KafkaErrorHandlingConfig (retry, then <topic>-dlt).
@Slf4j
@Service
@RequiredArgsConstructor
public class PatientDischargedConsumer {

    private final DischargeTaskCanceller canceller;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "PATIENT_DISCHARGED", groupId = "care-task-service-group")
    public void handle(ConsumerRecord<String, String> record) throws JsonProcessingException {
        JsonNode event = objectMapper.readTree(record.value());
        UUID patientId = patientIdOf(event, record.key());
        DischargeTaskCanceller.Result result = canceller.discharge(patientId, dischargedAtOf(event));
        log.info("PATIENT_DISCHARGED {}: {} care plan(s) deactivated, {} open task(s) cancelled", record.key(),
                result.plansDeactivated(), result.tasksCancelled());
    }

    // Informational only, so a missing or odd time never blocks the discharge.
    static Instant dischargedAtOf(JsonNode event) {
        try {
            return Instant.parse(event.get("dischargedAt").asText());
        } catch (RuntimeException e) {
            return Instant.now();
        }
    }

    static UUID patientIdOf(JsonNode event, String key) {
        JsonNode id = event == null ? null : event.get("patientPublicId");
        if (id == null || id.isNull() || id.asText().isBlank()) {
            throw new IllegalArgumentException("PATIENT_DISCHARGED " + key + " has no patientPublicId");
        }
        return UUID.fromString(id.asText()); // a malformed id is an IllegalArgumentException too: dead-lettered
    }
}
