package com.ucware.ai_orchestrator.messageaudiosummary.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(value = TestMessageAudioSummaryController.class,
        properties = {"api.version=v1", "message-audio-summary.test-api.enabled=false"})
class TestMessageAudioSummaryDisabledTests {
    @Autowired MockMvc mvc;

    @Test
    void disabledEndpointIsNotRegistered() throws Exception {
        mvc.perform(post("/api/v1/test/message-audio-summaries/label-triggered")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
    }
}
