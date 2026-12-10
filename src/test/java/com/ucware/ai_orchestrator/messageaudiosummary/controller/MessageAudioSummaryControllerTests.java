package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryOperationResult;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason;
import com.ucware.ai_orchestrator.messageaudiosummary.application.HandleLabelTriggeredAudioSummary;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;

@WebMvcTest(value = MessageAudioSummaryController.class, properties = "api.version=v1")
class MessageAudioSummaryControllerTests {

    private static final String PATH = "/api/v1/message-audio-summaries/label-triggered";
    private static final String BODY = """
            {
              "requestId":"request-1", "triggerId":"trigger-1", "tenantId":"ucware",
              "triggerType":"LABEL_MATCHED", "sourceRef":{"type":"MESSAGE","ref":"message-1"},
              "recipients":[{"userId":"user-1","voiceType":"D",
                "matchedLabelIds":["label-1"],"eligibleLabelIds":["label-1"]}],
              "occurredAt":"2026-12-03T00:00:00Z", "expiresAt":"2026-12-03T00:05:00Z",
              "audioOptions":{"voiceType":"D"}
            }
            """;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoBean HandleLabelTriggeredAudioSummary handler;

    @Test
    void acceptsIngressContractWithoutTopLevelUserOrRoutingAndReturns202() throws Exception {
        when(handler.handle(any())).thenAnswer(invocation -> {
            var request = invocation.getArgument(0, LabelTriggeredAudioSummaryRequest.class);
            return AudioSummaryOperationResult.created(new AudioSummaryLifecycle(request,
                    AudioSummaryLifecycle.Status.DETECTED, AudioSummaryVoiceType.D,
                    List.of(new RecipientAssessment("user-1", true, null)), Instant.now()));
        });
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isAccepted())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.requestId").value("request-1"))
                .andExpect(jsonPath("$.triggerId").value("trigger-1"))
                .andExpect(jsonPath("$.outcome").value("CREATED"))
                .andExpect(jsonPath("$.status").value("DETECTED"))
                .andExpect(jsonPath("$.requiredVoiceType").value("D"))
                .andExpect(jsonPath("$.eligibleRecipientCount").value(1));
        var captor = ArgumentCaptor.forClass(LabelTriggeredAudioSummaryRequest.class);
        verify(handler).handle(captor.capture());
        assertThat(captor.getValue().sourceRef().ref()).isEqualTo("message-1");
        assertThat(captor.getValue().recipients()).hasSize(1);
    }

    @Test
    void rejectionIsNotReportedAsAcceptedGeneration() throws Exception {
        when(handler.handle(any())).thenReturn(AudioSummaryOperationResult.rejected("TRIGGER_EXPIRED"));
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("REJECTED"))
                .andExpect(jsonPath("$.reason").value("TRIGGER_EXPIRED"))
                .andExpect(jsonPath("$.status").isEmpty());
    }

    @Test
    void explicitNullUserAndRoutingAreAcceptedForLabelPath() throws Exception {
        when(handler.handle(any())).thenReturn(AudioSummaryOperationResult.rejected("TRIGGER_EXPIRED"));
        ObjectNode body = (ObjectNode) mapper.readTree(BODY);
        body.putNull("userId").putNull("routingRef");
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("REJECTED"));
        verify(handler).handle(any());
    }

    @ParameterizedTest
    @EnumSource(Reason.class)
    void applicationErrorsUseSafeProblemDetails(Reason reason) throws Exception {
        when(handler.handle(any())).thenThrow(new AudioSummaryRequestException(reason,
                new IllegalStateException("internal database password")));
        HttpStatus expected = switch (reason) {
            case SOURCE_NOT_FOUND, EXECUTION_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case TENANT_NOT_ALLOWED -> HttpStatus.FORBIDDEN;
            case CONTRACT_CONFLICT -> HttpStatus.CONFLICT;
            default -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().is(expected.value()))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("about:blank"))
                .andExpect(jsonPath("$.title").value(expected.getReasonPhrase()))
                .andExpect(jsonPath("$.status").value(expected.value()))
                .andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("internal database password"))));
    }

    static Stream<String> invalidBodies() {
        return Stream.of(
                "{}", "null", "{", BODY.replace("\"request-1\"", "\"\""),
                BODY.replace("\"LABEL_MATCHED\"", "\"USER_REQUESTED\""),
                BODY.replace("\"MESSAGE\"", "\"CHAT_MESSAGE\""),
                BODY.replace("\"D\"", "\"INVALID\""),
                BODY.replace("\"D\"", "\"A\""),
                BODY.replace("\"voiceType\":\"D\"", "\"voiceType\":0"),
                BODY.replace("\"voiceType\":\"D\"", "\"voiceType\":true"),
                BODY.replace("\"eligibleLabelIds\":[\"label-1\"]", "\"eligibleLabelIds\":[]"),
                BODY.replace("\"eligibleLabelIds\":[\"label-1\"]", "\"eligibleLabelIds\":[\"other\"]"),
                BODY.replace("2026-12-03T00:05:00Z", "2026-12-03T00:00:00Z"),
                BODY.replace("\"tenantId\":\"ucware\"", "\"tenantId\":\"ucware\",\"userId\":\"user-1\""),
                BODY.replace("\"tenantId\":\"ucware\"", "\"tenantId\":\"ucware\",\"routingRef\":{}"),
                BODY.replace("\"audioOptions\":{\"voiceType\":\"D\"}", "\"audioOptions\":{\"voiceType\":\"S\"}"));
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void invalidContractsDoNotReachApplication(String body) throws Exception {
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("about:blank"))
                .andExpect(jsonPath("$.title").value("Bad Request"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").isNotEmpty());
        verifyNoInteractions(handler);
    }

    @Test
    void duplicateRecipientIsRejected() throws Exception {
        ObjectNode body = (ObjectNode) mapper.readTree(BODY);
        var recipients = body.withArray("recipients");
        recipients.add(recipients.get(0).deepCopy());
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400));
        verifyNoInteractions(handler);
    }
}
