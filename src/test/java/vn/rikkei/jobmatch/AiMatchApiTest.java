package vn.rikkei.jobmatch;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assertions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.jobmatch.ai.LlmClient;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AiMatchApiTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private LlmClient llmClient;

    @Test
    void invalidCvAndLimitReturnValidationErrorWithoutCallingLlm() throws Exception {
        postMatch("{\"cv\":\"short\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));
        postMatch("{\"limit\":3}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));
        postMatch("{\"cv\":\"" + " ".repeat(50) + "\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));
        postMatch("{\"cv\":\"" + "x".repeat(6001) + "\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));
        postMatch("{\"cv\":\"" + validCv() + "\",\"limit\":0}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));
        postMatch("{\"cv\":\"" + validCv() + "\",\"limit\":6}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));
        verifyNoInteractions(llmClient);
    }

    @Test
    void sendsTwoMessagesAndNormalizesModelOutputAgainstOpenJobsInDatabase() throws Exception {
        String cv = validCv() + " CV_PRIVATE_MARKER";
        String output = """
                {
                  "skills": [" Java ", "java", "SQL", "", %s],
                  "level": "fReShEr",
                  "matches": [
                    {"jobId": 3, "score": 80.4, "reason": "third"},
                    {"jobId": 1, "score": 150, "reason": "first"},
                    {"jobId": 2, "score": 80.2, "reason": "second"},
                    {"jobId": 2, "score": 99, "reason": "duplicate"},
                    {"jobId": 4, "score": 100, "reason": "closed"},
                    {"jobId": 999, "score": 100, "reason": "invented"}
                  ]
                }
                """.formatted(skillsPastLimit());
        when(llmClient.complete(anyString())).thenReturn(completion(
                "Analysis complete:\n```json\n" + output + "\n```\nEnd of response."));

        mvc.perform(post("/api/ai/match")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cv\":\"" + cv + "\",\"limit\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("gemini-2.5-flash"))
                .andExpect(jsonPath("$.skills.length()").value(20))
                .andExpect(jsonPath("$.skills[0]").value("Java"))
                .andExpect(jsonPath("$.skills[1]").value("SQL"))
                .andExpect(jsonPath("$.level").value("FRESHER"))
                .andExpect(jsonPath("$.matches.length()").value(3))
                .andExpect(jsonPath("$.matches[0].jobId").value(1))
                .andExpect(jsonPath("$.matches[0].score").value(100))
                .andExpect(jsonPath("$.matches[0].title").value("Thực tập sinh Java"))
                .andExpect(jsonPath("$.matches[0].company").value("Rikkei Soft"))
                .andExpect(jsonPath("$.matches[1].jobId").value(2))
                .andExpect(jsonPath("$.matches[1].score").value(80))
                .andExpect(jsonPath("$.matches[1].title").value("Fresher Frontend React"))
                .andExpect(jsonPath("$.matches[2].jobId").value(3));

        var payloadCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(llmClient).complete(payloadCaptor.capture());
        JsonNode payload = objectMapper.readTree(payloadCaptor.getValue());
        Assertions.assertEquals("gemini-2.5-flash", payload.path("model").asText());
        JsonNode messages = payload.path("messages");
        Assertions.assertEquals(2, messages.size());
        Assertions.assertEquals("system", messages.get(0).path("role").asText());
        Assertions.assertEquals("user", messages.get(1).path("role").asText());
        Assertions.assertEquals(cv, messages.get(1).path("content").asText());
        Assertions.assertFalse(messages.get(0).path("content").asText().contains("CV_PRIVATE_MARKER"));
        Assertions.assertTrue(messages.get(0).path("content").asText().contains("\"id\":1"));
        Assertions.assertTrue(messages.get(0).path("content").asText().contains("Thực tập sinh Java"));
        Assertions.assertFalse(messages.get(0).path("content").asText().contains("Middle DevOps"));
    }

    @Test
    void retriesMalformedOutputOnlyOnceThenReturnsAiBadOutput() throws Exception {
        when(llmClient.complete(anyString()))
                .thenReturn(completion("not json"))
                .thenReturn(completion("still not json"));

        postMatch("{\"cv\":\"" + validCv() + "\"}")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("AI_BAD_OUTPUT"));

        verify(llmClient, times(2)).complete(anyString());
    }

    @Test
    void omittedLimitDefaultsToThree() throws Exception {
        when(llmClient.complete(anyString())).thenReturn(completion("""
                {"skills":[],"level":"UNKNOWN","matches":[
                  {"jobId":1,"score":70,"reason":"one"},
                  {"jobId":2,"score":60,"reason":"two"},
                  {"jobId":3,"score":50,"reason":"three"}
                ]}
                """));

        postMatch("{\"cv\":\"" + validCv() + "\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.matches.length()").value(3))
                .andExpect(jsonPath("$.level").isEmpty());
    }

    @Test
    void llmUnavailableIsReturnedAsServiceUnavailable() throws Exception {
        when(llmClient.complete(anyString()))
                .thenThrow(new vn.rikkei.jobmatch.common.BusinessException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "AI_UNAVAILABLE", "Dịch vụ AI hiện không khả dụng"));

        postMatch("{\"cv\":\"" + validCv() + "\"}")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE"));
    }

    private org.springframework.test.web.servlet.ResultActions postMatch(String body) throws Exception {
        return mvc.perform(post("/api/ai/match").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String validCv() {
        return "Experienced Java developer with Spring Boot and SQL project experience.";
    }

    private static String skillsPastLimit() {
        return "\"Skill01\", \"Skill02\", \"Skill03\", \"Skill04\", \"Skill05\", \"Skill06\", "
                + "\"Skill07\", \"Skill08\", \"Skill09\", \"Skill10\", \"Skill11\", \"Skill12\", "
                + "\"Skill13\", \"Skill14\", \"Skill15\", \"Skill16\", \"Skill17\", \"Skill18\", \"Skill19\"";
    }

    private static String completion(String content) {
        ObjectMapper mapper = new ObjectMapper();
        var response = mapper.createObjectNode();
        response.putArray("choices").addObject().putObject("message").put("content", content);
        return response.toString();
    }
}
