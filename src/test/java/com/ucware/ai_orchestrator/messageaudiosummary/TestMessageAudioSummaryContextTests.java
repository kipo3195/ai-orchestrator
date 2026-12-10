package com.ucware.ai_orchestrator.messageaudiosummary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client.TestMessageAudioSummarySourceRouter;

@ActiveProfiles("test")
@SpringBootTest(properties = {"message-audio-summary.test-api.enabled=true",
        "message-audio-summary.test-api.api-key=context-test-key"})
@AutoConfigureMockMvc
class TestMessageAudioSummaryContextTests {
    @Autowired MockMvc mvc;
    @Autowired AudioSummarySourceQuery source;

    @Test
    void enabledApplicationWiresRouterAndProtectsTestEndpoint() throws Exception {
        assertThat(source).isInstanceOf(TestMessageAudioSummarySourceRouter.class);
        mvc.perform(post("/api/v1/test/message-audio-summaries/label-triggered")
                .contentType(MediaType.APPLICATION_JSON).content("""
                {"requestId":"context-test-request","triggerId":"context-test-trigger","tenantId":"ucware",
                 "triggerType":"LABEL_MATCHED","sourceRef":{"type":"MESSAGE","ref":"context-test"},
                 "recipients":[{"userId":"user-1","voiceType":"D",
                    "matchedLabelIds":["label"],"eligibleLabelIds":["label"]}],
                 "occurredAt":"2026-12-10T00:00:00Z","expiresAt":"2026-12-10T01:00:00Z",
                 "audioOptions":{"voiceType":"D"},"message":{"body":"test body","bodyFormat":"TEXT"}}
                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("about:blank"))
                .andExpect(jsonPath("$.title").value("Forbidden"))
                .andExpect(jsonPath("$.status").value(403));
    }
}
