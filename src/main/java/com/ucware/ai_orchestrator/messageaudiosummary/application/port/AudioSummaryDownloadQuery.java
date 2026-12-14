package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.util.Optional;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;

public interface AudioSummaryDownloadQuery {
    Optional<Snapshot> find(String tenantId, String userId, String audioRef, int chunkIndex);
    record Snapshot(String generationId, String executionId, int totalChunks, boolean failed, Chunk chunk) { }
}
