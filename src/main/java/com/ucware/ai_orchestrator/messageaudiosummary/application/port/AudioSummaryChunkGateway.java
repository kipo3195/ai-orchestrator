package com.ucware.ai_orchestrator.messageaudiosummary.application.port;

import java.io.InputStream;
import com.ucware.ai_orchestrator.messageaudiosummary.domain.AudioSummaryExecutionResult.Chunk;

public interface AudioSummaryChunkGateway {
    InputStream open(String tenantId, String audioRef, Chunk chunk);
}
