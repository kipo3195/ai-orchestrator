package com.ucware.ai_orchestrator.messageaudiosummary.domain;

import java.util.Collection;

public enum AudioSummaryVoiceType {
    D, S, A;

    public static AudioSummaryVoiceType aggregate(Collection<AudioSummaryVoiceType> types) {
        if (types.isEmpty() || types.contains(A)) {
            throw new IllegalArgumentException("Expected at least one D/S voice type");
        }
        return types.contains(D) && types.contains(S) ? A : types.iterator().next();
    }
}
