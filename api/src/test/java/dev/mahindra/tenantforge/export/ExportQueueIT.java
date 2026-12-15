package dev.mahindra.tenantforge.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.mahindra.tenantforge.IntegrationTest;

import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

/** What POST /api/exports puts on the queue, and what happens when SQS can't take it. */
class ExportQueueIT extends IntegrationTest {

    @MockitoBean
    SqsClient sqs;

    @Autowired
    MockMvc mvc;

    @Autowired
    ExportRepository exports;

    @Autowired
    ObjectMapper json;

    @Test
    void theQueuedMessageCarriesTheTenantOfTheRequest() throws Exception {
        when(sqs.sendMessage(any(SendMessageRequest.class))).thenReturn(SendMessageResponse.builder().build());

        String body = mvc.perform(post("/api/exports").with(user(ZENITH, "tenant_admin")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("queued"))
                .andReturn().getResponse().getContentAsString();
        String exportId = json.readTree(body).path("id").asText();

        ArgumentCaptor<SendMessageRequest> sent = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(sqs).sendMessage(sent.capture());
        ExportQueue.ExportMessage message = json.readValue(sent.getValue().messageBody(), ExportQueue.ExportMessage.class);
        assertThat(message.tenantId()).isEqualTo(ZENITH);
        assertThat(message.exportId().toString()).isEqualTo(exportId);
        assertThat(sent.getValue().messageAttributes().get("tenant_id").stringValue()).isEqualTo(ZENITH.toString());
    }

    @Test
    void whenSqsIsDownTheCallerGets503AndTheJobIsMarkedFailedNotLeftQueued() throws Exception {
        when(sqs.sendMessage(any(SendMessageRequest.class))).thenThrow(SdkClientException.create("connection refused"));

        mvc.perform(post("/api/exports").with(user(ZENITH, "tenant_admin")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("service_unavailable"));

        List<ExportJob> jobs = asTenant(ZENITH, () -> exports.findTop20ByOrderByCreatedAtDesc());
        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).getStatus()).isEqualTo("failed");
        assertThat(jobs.get(0).getError()).contains("request it again");

        mvc.perform(get("/api/exports/" + jobs.get(0).getId()).with(user(ZENITH, "tenant_admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("failed"));
    }
}
