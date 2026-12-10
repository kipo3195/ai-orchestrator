package com.ucware.ai_orchestrator.messageaudiosummary.domain;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Reserved namespace for supplied test messages; never queried from Message owner. */
public final class TestAudioSummarySource {
    private static final String PREFIX = "test-message:";

    private TestAudioSummarySource() { }

    public static boolean isTest(String ref) {
        return ref.startsWith(PREFIX);
    }

    public static String reference(String tenantId, String suppliedRef) {
        return PREFIX + UUID.nameUUIDFromBytes((tenantId + "\0" + suppliedRef).getBytes(StandardCharsets.UTF_8));
    }
}
