package com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import com.ucware.ai_orchestrator.messageaudiosummary.application.port.AudioSummaryExecutionGateway.BodyFormat;

@ConfigurationProperties(prefix = "message-audio-summary.message-query")
public record AudioSummaryQueryProperties(
        URI baseUrl, String path, String tenantId, Duration connectTimeout, Duration requestTimeout,
        String subjectField, String bodyField,
        BodyFormat bodyFormat) {

    public AudioSummaryQueryProperties(URI baseUrl, String path, String tenantId,
            Duration connectTimeout, Duration requestTimeout) {
        this(baseUrl, path, tenantId, connectTimeout, requestTimeout, null, null, null);
    }

    @ConstructorBinding
    public AudioSummaryQueryProperties {
        path = path == null || path.isBlank() ? "/rest/his_note" : path;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(5) : requestTimeout;
        subjectField = subjectField == null || subjectField.isBlank() ? "msg_subject" : subjectField;
        bodyField = bodyField == null || bodyField.isBlank() ? "msg_srh_contents" : bodyField;
        bodyFormat = bodyFormat == null ? BodyFormat.HTML : bodyFormat;
        if (connectTimeout.isNegative() || connectTimeout.isZero()
                || requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("Message audio summary query timeouts must be positive");
        }
        if (baseUrl != null && (tenantId == null || tenantId.isBlank())) {
            throw new IllegalArgumentException("Message audio summary owner tenant-id must be configured");
        }
    }

    public URI queryUri() {
        if (baseUrl == null) {
            throw new IllegalStateException("Message audio summary owner base-url must be configured");
        }
        return URI.create(baseUrl.toString().replaceAll("/+$", "") + (path.startsWith("/") ? path : "/" + path));
    }
}
