package dev.mahindra.tenantforge.export;

import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.mahindra.tenantforge.TenantForgeProperties;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

/**
 * Hands slow work to SQS so it leaves the request path. Messages are sent only after the transaction that created
 * the job commits; a worker never picks up a job whose row doesn't exist yet.
 */
@Component
public class ExportQueue {

    private static final Logger log = LoggerFactory.getLogger(ExportQueue.class);

    private final SqsClient sqs;
    private final ObjectMapper json;
    private final String queueUrl;

    public ExportQueue(SqsClient sqs, ObjectMapper json, TenantForgeProperties props) {
        this.sqs = sqs;
        this.json = json;
        this.queueUrl = props.aws().exportQueueUrl();
    }

    /**
     * Sends {@code message} once the current transaction has committed. If SQS refuses it, {@code onSendFailure} runs
     * instead: the job row is committed by then, so the caller decides what happens to it.
     */
    public void sendAfterCommit(ExportMessage message, Runnable onSendFailure) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            sendOrReport(message, onSendFailure);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                sendOrReport(message, onSendFailure);
            }
        });
    }

    private void sendOrReport(ExportMessage message, Runnable onSendFailure) {
        try {
            send(message);
        } catch (SdkException e) {
            log.error("Could not queue export {} for tenant {}: {}", message.exportId(), message.tenantId(), e.getMessage());
            onSendFailure.run();
        }
    }

    void send(ExportMessage message) {
        try {
            sqs.sendMessage(SendMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .messageBody(json.writeValueAsString(message))
                    .messageAttributes(Map.of("tenant_id", MessageAttributeValue.builder()
                            .dataType("String").stringValue(message.tenantId().toString()).build()))
                    .build());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public record ExportMessage(UUID exportId, UUID tenantId, String kind) {
    }
}
