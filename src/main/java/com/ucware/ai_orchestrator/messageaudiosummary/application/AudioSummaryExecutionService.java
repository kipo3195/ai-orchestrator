package com.ucware.ai_orchestrator.messageaudiosummary.application;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionRepository;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummarySourceQuery;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.LabelTriggeredAudioSummaryRequest.SourceRef;

@Service
public class AudioSummaryExecutionService {
    private static final Logger logger = LoggerFactory.getLogger(AudioSummaryExecutionService.class);
    private final AudioSummaryExecutionRepository repository;
    private final AudioSummarySourceQuery source;
    private final AudioSummaryExecutionGateway gateway;

    public AudioSummaryExecutionService(AudioSummaryExecutionRepository repository,
            AudioSummarySourceQuery source, AudioSummaryExecutionGateway gateway) {
        this.repository = repository;
        this.source = source;
        this.gateway = gateway;
    }

    public void dispatchPending(int limit) {
        dispatch(repository.pending(limit));
    }

    public void dispatchPending(String tenantId, SourceRef source) {
        dispatch(repository.pending(tenantId, source));
    }

    private void dispatch(List<AudioSummaryExecutionRepository.Pending> pendingGenerations) {
        var sources = new java.util.HashSet<java.util.Map.Entry<String, SourceRef>>();
        for (var pending : pendingGenerations) {
            if (!sources.add(java.util.Map.entry(pending.tenantId(), pending.source()))) { continue; }
            try {
                repository.postponePending(pending);
                var message = source.findContent(pending.tenantId(), pending.source().ref(), pending.recipientIds());
                repository.prepare(pending, message).ifPresent(this::dispatch);
            } catch (RuntimeException exception) {
                logger.warn("Audio summary preparation remains pending. generationId={}, errorType={}",
                        pending.generationId(), exception.getClass().getSimpleName());
            }
        }
    }

    private void dispatch(AudioSummaryExecutionGateway.Command command) {
        try {
            repository.apply(command.tenantId(), gateway.start(command));
        } catch (RuntimeException exception) {
            logger.warn("Audio summary dispatch is uncertain. executionId={}, errorType={}",
                    command.executionId(), exception.getClass().getSimpleName());
        }
    }

    public void reconcile(int limit) {
        for (var command : repository.running(limit)) {
            try {
                repository.postpone(command.tenantId(), command.executionId());
                var result = gateway.status(command.tenantId(), command.executionId());
                if (result.status() == AudioSummaryExecutionResult.Status.NOT_FOUND) {
                    // Same execution ID and persisted input: the Omni contract requires idempotent start.
                    dispatch(command);
                } else {
                    repository.apply(command.tenantId(), result);
                }
            } catch (RuntimeException exception) {
                logger.warn("Audio summary reconciliation remains pending. executionId={}, errorType={}",
                        command.executionId(), exception.getClass().getSimpleName());
            }
        }
    }

    public boolean receive(String tenantId, AudioSummaryExecutionResult result) {
        return repository.apply(tenantId, result);
    }
}
