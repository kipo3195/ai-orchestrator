package com.ucware.ai_orchestrator.messageaudiosummary.application;

import static com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryRequestException.Reason.*;
import static com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryVoiceType.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery.SourceAccess;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryLifecycle.RecipientAssessment;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.Recipient;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;
import com.ucware.ai_orchestrator.policy.application.AiExecutionPolicyService;
import com.ucware.ai_orchestrator.policy.domain.AiExecutionPolicyDecision;
import com.ucware.ai_orchestrator.policy.domain.AiExecutionPolicyReason;
import com.ucware.ai_orchestrator.policy.domain.AiFeature;

class MessageAudioSummaryTriggerServiceTests {
    private static final Instant NOW = Instant.parse("2026-12-03T00:00:00Z");
    private final AudioSummaryRepository repository = mock(AudioSummaryRepository.class);
    private final AudioSummarySourceQuery query = mock(AudioSummarySourceQuery.class);
    private final AiExecutionPolicyService policies = mock(AiExecutionPolicyService.class);
    private final MessageAudioSummaryTriggerService service =
            new MessageAudioSummaryTriggerService(repository, query, policies);

    @BeforeEach
    void setUp() {
        when(repository.currentTime()).thenReturn(NOW);
        when(query.findMessage(anyString(), anyString(), anyList()))
                .thenReturn(Optional.of(new SourceAccess("ucware", "message-1", Set.of("d", "s"), "sender-1", "발신자")));
        when(policies.evaluateFeatureForUser(anyString(), any(), anyString()))
                .thenReturn(AiExecutionPolicyDecision.allow());
        when(repository.create(any(), any(), anyList(), nullable(String.class), nullable(String.class))).thenAnswer(invocation ->
                new AudioSummaryRepository.CreationResult(true, new AudioSummaryLifecycle(
                        invocation.getArgument(0), AudioSummaryLifecycle.Status.DETECTED,
                        invocation.getArgument(1), invocation.getArgument(2), NOW), List.of()));
    }

    @Test
    void missingSourceNeverCreatesLifecycleOrEvaluatesPolicies() {
        when(query.findMessage(anyString(), anyString(), anyList())).thenReturn(Optional.empty());
        assertFailure(SOURCE_NOT_FOUND);
        verifyNoInteractions(policies);
    }

    @Test
    void ownerFailureNeverCreatesLifecycle() {
        when(query.findMessage(anyString(), anyString(), anyList())).thenThrow(new IllegalStateException());
        assertFailure(SOURCE_UNAVAILABLE);
    }

    @Test
    void wrongSourceScopeNeverCreatesLifecycle() {
        when(query.findMessage(anyString(), anyString(), anyList()))
                .thenReturn(Optional.of(new SourceAccess("other-tenant", "message-1", Set.of("d"))));
        assertFailure(SOURCE_UNAVAILABLE);
    }

    @Test
    void mixedVoicesShareOneAcceptedRequest() {
        var result = service.handle(request());
        assertThat(result.outcome()).isEqualTo(AudioSummaryOperationResult.Outcome.CREATED);
        assertThat(result.lifecycle().requiredVoiceType()).isEqualTo(A);
        var order = inOrder(query, policies, repository);
        order.verify(query).findMessage("ucware", "message-1", List.of("d", "s"));
        order.verify(policies).evaluateFeatureForUser("ucware", AiFeature.MESSAGE_AUDIO_SUMMARY, "d");
        order.verify(policies).evaluateFeatureForUser("ucware", AiFeature.MESSAGE_AUDIO_SUMMARY, "s");
        order.verify(repository).create(eq(request()), eq(A), anyList(), eq("sender-1"), eq("발신자"));
    }

    @Test
    void policyDeniedRecipientDoesNotAffectAllowedRecipientAndVoiceIsRecomputed() {
        when(policies.evaluateFeatureForUser("ucware", AiFeature.MESSAGE_AUDIO_SUMMARY, "s"))
                .thenReturn(AiExecutionPolicyDecision.rejected(AiExecutionPolicyReason.USER_AI_DISABLED));
        var result = service.handle(request());
        assertThat(result.lifecycle().requiredVoiceType()).isEqualTo(D);
        assertThat(result.lifecycle().recipients()).containsExactly(
                new RecipientAssessment("d", true, null),
                new RecipientAssessment("s", false, "POLICY_USER_AI_DISABLED"));
        assertThat(result.lifecycle().request().requestedVoiceType()).isEqualTo(A);
    }

    @Test
    void inaccessibleRecipientIsExcluded() {
        when(query.findMessage(anyString(), anyString(), anyList()))
                .thenReturn(Optional.of(new SourceAccess("ucware", "message-1", Set.of("s"))));
        var result = service.handle(request());
        assertThat(result.lifecycle().requiredVoiceType()).isEqualTo(S);
        assertThat(result.lifecycle().recipients()).contains(new RecipientAssessment("d", false, "PERMISSION_DENIED"));
    }

    @Test
    void noAllowedRecipientDoesNotCreateLifecycle() {
        when(query.findMessage(anyString(), anyString(), anyList()))
                .thenReturn(Optional.of(new SourceAccess("ucware", "message-1", Set.of())));
        assertThat(service.handle(request()).reason()).isEqualTo("NO_ELIGIBLE_RECIPIENTS");
        verify(repository, never()).create(any(), any(), anyList(), nullable(String.class), nullable(String.class));
    }

    @Test
    void partialPolicyOutageDoesNotCreateAPartialRequest() {
        when(policies.evaluateFeatureForUser("ucware", AiFeature.MESSAGE_AUDIO_SUMMARY, "s"))
                .thenReturn(AiExecutionPolicyDecision.rejected(AiExecutionPolicyReason.USER_POLICY_UNAVAILABLE));
        assertFailure(POLICY_UNAVAILABLE);
    }

    @Test
    void policyExceptionIsUnavailable() {
        when(policies.evaluateFeatureForUser(anyString(), any(), anyString())).thenThrow(new IllegalStateException());
        assertFailure(POLICY_UNAVAILABLE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiredTriggerNeverCreatesLifecycle(boolean expiresDuringLookup) {
        if (expiresDuringLookup) {
            when(repository.currentTime()).thenReturn(NOW, NOW.plusSeconds(300));
        } else {
            when(repository.currentTime()).thenReturn(NOW.plusSeconds(300));
        }
        assertThat(service.handle(request()).reason()).isEqualTo("TRIGGER_EXPIRED");
        verify(repository, never()).create(any(), any(), anyList(), nullable(String.class), nullable(String.class));
        if (!expiresDuringLookup) {
            verifyNoInteractions(query, policies);
        }
    }

    private void assertFailure(AudioSummaryRequestException.Reason reason) {
        assertThatThrownBy(() -> service.handle(request()))
                .isInstanceOfSatisfying(AudioSummaryRequestException.class,
                        exception -> assertThat(exception.reason()).isEqualTo(reason));
        verify(repository, never()).create(any(), any(), anyList(), nullable(String.class), nullable(String.class));
    }

    private LabelTriggeredAudioSummaryRequest request() {
        return new LabelTriggeredAudioSummaryRequest("request-1", "trigger-1", "ucware", "LABEL_MATCHED",
                new SourceRef("MESSAGE", "message-1"),
                List.of(new Recipient("d", D, List.of("label-d"), List.of("label-d")),
                        new Recipient("s", S, List.of("label-s"), List.of("label-s"))), NOW, NOW.plusSeconds(300), A);
    }
}
