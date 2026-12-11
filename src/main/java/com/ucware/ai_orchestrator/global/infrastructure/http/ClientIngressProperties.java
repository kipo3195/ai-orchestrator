package com.ucware.ai_orchestrator.global.infrastructure.http;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import com.ucware.ai_orchestrator.global.infrastructure.http.ServiceApiKeyProperties.ApiKey;

@ConfigurationProperties("client-ingress")
public record ClientIngressProperties(URI baseUrl, Map<String, URI> ownerBaseUrls, String deliveryPath,
        Duration connectTimeout, Duration requestTimeout, ApiKey apiKey) {
    public ClientIngressProperties {
        ownerBaseUrls = ownerBaseUrls == null ? Map.of() : Map.copyOf(ownerBaseUrls);
        deliveryPath = deliveryPath == null ? "/ai/deliveries" : deliveryPath;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(5) : requestTimeout;
        apiKey = apiKey == null ? new ApiKey("X-Service-Key", "") : apiKey;
        if (deliveryPath.isBlank() || connectTimeout.isNegative() || connectTimeout.isZero()
                || requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("Invalid Client Ingress configuration");
        }
    }

    public URI uri(String path) {
        if (baseUrl == null || baseUrl.getHost() == null
                || !("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme()))
                || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null || baseUrl.getUserInfo() != null) {
            throw new IllegalArgumentException("A valid Client Ingress base URL is required");
        }
        if (path == null || !path.startsWith("/") || path.startsWith("//")) {
            throw new IllegalArgumentException("Client Ingress path must start with a single slash");
        }
        return URI.create(baseUrl.toString().replaceAll("/+$", "") + path);
    }
}
