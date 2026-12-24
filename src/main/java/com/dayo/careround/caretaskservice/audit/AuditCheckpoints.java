package com.dayo.careround.caretaskservice.audit;

import com.dayo.careround.caretaskservice.services.KafkaEventSender;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The head of the chain, kept outside this service's database: the chain alone cannot show that its newest entries were cut off or that all of it was rewritten. */
@Slf4j
@Component
public class AuditCheckpoints {

    public static final String TOPIC = "audit.checkpoints";
    private static final Duration PATIENCE = Duration.ofSeconds(20);

    private final AuditEntryRepository entries;
    private final KafkaEventSender sender;
    private final KafkaAdmin admin;
    private final ConsumerFactory<?, ?> consumers;
    private final String service;
    private long published; // only the audit thread uses it

    public AuditCheckpoints(AuditEntryRepository entries, KafkaEventSender sender, KafkaAdmin admin, ConsumerFactory<?, ?> consumers,
                            @Value("${spring.application.name}") String service) {
        this.entries = entries;
        this.sender = sender;
        this.admin = admin;
        this.consumers = consumers;
        this.service = service;
    }

    // Never expires. Created by hand before the first message: a topic Kafka creates by itself would forget after a week.
    static NewTopic topic() {
        return TopicBuilder.name(TOPIC).partitions(1).config("cleanup.policy", "delete").config("retention.ms", "-1").config("retention.bytes", "-1").build();
    }

    // Also when the topic exists already: somebody else may have created it with a time limit.
    private void keepForEver() {
        admin.createOrModifyTopics(topic());
        var never = List.of("retention.ms", "retention.bytes").stream()
                .map(name -> new AlterConfigOp(new ConfigEntry(name, "-1"), AlterConfigOp.OpType.SET)).toList();
        try (Admin client = Admin.create(admin.getConfigurationProperties())) {
            client.incrementalAlterConfigs(Map.of(new ConfigResource(ConfigResource.Type.TOPIC, TOPIC), never)).all().get(PATIENCE.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("The topic " + TOPIC + " could not be set up", e);
        }
    }

    public void publish() {
        AuditEntry head = entries.findTopByOrderBySeqDesc().orElse(null);
        if (head == null || head.getSeq() == published) return;
        keepForEver(); // every time: a topic deleted meanwhile would come back with a time limit
        String payload = "{\"schemaVersion\":1,\"service\":\"%s\",\"seq\":%d,\"entryHash\":\"%s\",\"timestamp\":\"%s\"}"
                .formatted(service, head.getSeq(), head.getEntryHash(), head.getTimestamp());
        if (sender.send(TOPIC, service + ":" + head.getSeq() + ":" + head.getEntryHash(), payload) == KafkaEventSender.Result.SENT) {
            published = head.getSeq();
        } // else at the next turn
    }

    /** seq -> hash of every checkpoint of this service. Throws when Kafka cannot be read to its end. */
    @SuppressWarnings("unchecked")
    TreeMap<Long, String> all() {
        TreeMap<Long, String> found = new TreeMap<>();
        Properties reading = new Properties();
        reading.setProperty("allow.auto.create.topics", "false"); // Kafka would create it with a time limit
        reading.setProperty("auto.offset.reset", "earliest");
        reading.setProperty("enable.auto.commit", "false"); // it reads on its own: no listener is disturbed
        try (Consumer<String, String> consumer = (Consumer<String, String>) consumers.createConsumer(null, "audit-verify", null, reading)) {
            if (consumer.partitionsFor(TOPIC, PATIENCE).isEmpty()) return found;
            TopicPartition partition = new TopicPartition(TOPIC, 0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            long end = consumer.endOffsets(List.of(partition), PATIENCE).get(partition);
            long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
            while (consumer.position(partition, PATIENCE) < end) {
                if (System.nanoTime() > deadline) throw new IllegalStateException("The checkpoints could not be read in time");
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofSeconds(1))) {
                    String[] key = record.key() == null ? new String[0] : record.key().split(":");
                    if (key.length != 3 || !key[0].equals(service) || !key[1].matches("[0-9]{1,18}")) continue;
                    String earlier = found.putIfAbsent(Long.parseLong(key[1]), key[2]); // the first one counts: a later one could be forged after a rewrite
                    if (earlier != null && !earlier.equals(key[2])) log.error("AUDIT two different checkpoints for entry {}", key[1]);
                }
            }
        }
        return found;
    }
}
