package dev.mahindra.tenantforge.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.mahindra.tenantforge.TenantForgeProperties;

import software.amazon.awssdk.services.sqs.SqsClient;

/** A worker without a queue URL must refuse to start instead of polling nothing forever. */
class SqsExportWorkerTest {

    @Test
    void workerWithoutQueueUrlFailsAtStartup() {
        assertThatThrownBy(() -> worker(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EXPORT_QUEUE_URL");
        assertThatThrownBy(() -> worker(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void workerWithQueueUrlIsCreatedButNotStarted() {
        SqsExportWorker worker = worker("https://sqs.ap-south-1.amazonaws.com/123456789012/tenantforge-exports");
        assertThat(worker.isRunning()).isFalse();
    }

    private static SqsExportWorker worker(String queueUrl) {
        TenantForgeProperties props = new TenantForgeProperties(
                null,
                null,
                new TenantForgeProperties.Aws("ap-south-1", null, null, queueUrl, "bucket", "none", null,
                        Duration.ofMinutes(15)),
                null,
                new TenantForgeProperties.Worker(true, 3),
                null,
                false);
        return new SqsExportWorker(mock(SqsClient.class), new ObjectMapper(), mock(ExportProcessor.class), props);
    }
}
