package com.ucware.ai_orchestrator.global.infrastructure.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ClientIngressPropertiesTests {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Config.class)
            .withPropertyValues(
                    "spring.profiles.active=test",
                    "spring.config.import=classpath:config/client-ingress.properties",
                    "CLIENT_INGRESS_BASE_URL=http://127.0.0.1:8081",
                    "client-ingress.owner-base-urls[owner-1]=${client-ingress.base-url}",
                    "service-api-keys.ws.header-name=X-Existing-WS-Key",
                    "service-api-keys.ws.value=existing-key");

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ClientIngressProperties.class)
    static class Config { }

    @Test
    void sharesBaseUrlWithOwnerMappingAndKeepsExistingAuthenticationAsDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var properties = context.getBean(ClientIngressProperties.class);
            assertThat(properties.baseUrl()).isEqualTo(URI.create("http://127.0.0.1:8081"));
            assertThat(properties.ownerBaseUrls().get("owner-1")).isEqualTo(properties.baseUrl());
            assertThat(properties.deliveryPath()).isEqualTo("/ai/deliveries");
            assertThat(properties.apiKey().headerName()).isEqualTo("X-Existing-WS-Key");
            assertThat(properties.apiKey().value()).isEqualTo("existing-key");
            assertThat(properties.uri("/ai/deliveries/message-audio-summary/ready-notifications"))
                    .isEqualTo(URI.create("http://127.0.0.1:8081/ai/deliveries/message-audio-summary/ready-notifications"));
        });
    }

    @Test
    void explicitIngressAuthenticationOverridesWsAuthentication() {
        runner.withPropertyValues("CLIENT_INGRESS_API_KEY_HEADER=X-Ingress-Key", "CLIENT_INGRESS_API_KEY=ingress-key",
                "CLIENT_INGRESS_DELIVERY_PATH=/custom/deliveries")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var properties = context.getBean(ClientIngressProperties.class);
                    assertThat(properties.apiKey().headerName()).isEqualTo("X-Ingress-Key");
                    assertThat(properties.apiKey().value()).isEqualTo("ingress-key");
                    assertThat(properties.deliveryPath()).isEqualTo("/custom/deliveries");
                    assertThat(properties.toString()).doesNotContain("ingress-key", "existing-key");
                });
    }
}
