package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.async;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryExecutionService;
import com.ucware.ai_orchestrator.messageaudiosummary.application.AudioSummaryWorkAvailable;

@Component
@ConditionalOnProperty(prefix = "omni-ai.message-audio-summary", name = "enabled", havingValue = "true")
public class AudioSummaryAfterCommitDispatcher {
    private static final Logger logger = LoggerFactory.getLogger(AudioSummaryAfterCommitDispatcher.class);
    private final Executor executor;
    private final AudioSummaryExecutionService service;

    public AudioSummaryAfterCommitDispatcher(@Qualifier("audioSummaryExecutor") Executor executor,
            AudioSummaryExecutionService service) {
        this.executor = executor;
        this.service = service;
    }

    // Spring이 관리하는 객체에 같은 이벤트 타입을 받는 수신 메서드를 여러 개 등록하면, 이벤트 한 번에 모두 호출 대상이 됩니다. 메서드 이름은 관계없습니다.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onWorkAvailable(AudioSummaryWorkAvailable event) {
        try {
            executor.execute(() -> service.dispatchPending(event.tenantId(), event.source()));
        } catch (RejectedExecutionException exception) {
            // The committed QUEUED rows remain the recovery scheduler's source of truth.
            logger.warn("Audio summary executor rejected work; recovery will retry. tenantId={}, sourceRef={}",
                    event.tenantId(), event.source().ref());
        }
    }
}
