package com.bistu.hkgrag.Evaluation;

import com.bistu.hkgrag.config.PromptConfig;
import com.bistu.hkgrag.dao.milvus.model.DoFile;
import com.bistu.hkgrag.dao.milvus.service.FileService;
import com.bistu.hkgrag.llm.config.TokenUsageTracker;
import com.bistu.hkgrag.llm.service.BaseLineService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class NaiveRAGUsageTest {
    private final RestClient.Builder http = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
    private final ObjectMapper mapper = new ObjectMapper();

    private void reply(String usage) {
        String body = """
                {"id":"mock","model":"offline","object":"chat.completion","created":1,
                 "choices":[{"index":0,"message":{"role":"assistant","content":"一楼"},"finish_reason":"stop"}],
                 "usage":%s}
                """.formatted(usage);
        server.expect(requestTo("https://mock.invalid/v1/chat/completions"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private Path run(Path dir) throws IOException {
        var api = OpenAiApi.builder().baseUrl("https://mock.invalid").apiKey("offline").restClientBuilder(http).build();
        var registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new TokenUsageTracker());
        var model = OpenAiChatModel.builder().openAiApi(api).observationRegistry(registry).build();
        var files = new FileService(null, null) {
            @Override
            public List<DoFile> vectorSearchByContent(String question, int topK) {
                return List.of(new DoFile("f", "c", "通知", "地点为一楼"));
            }
        };
        var service = new BaseLineService(files, ChatClient.builder(model).build(), new PromptConfig());
        Path input = Files.writeString(dir.resolve("questions.jsonl"), """
                {"fileId":"f","type":"SINGLE_HOP","question":"考试地点？","answer":"一楼"}
                {"fileId":"g","type":"SAME_DOC_Multi_HOP","question":"会议地点？","answer":"一楼"}
                """);
        return Evaluation.runNaiveRAG(input, service);
    }

    @Test
    void countsEachResponseOnceAndSummarizesBothQuestions(@TempDir Path dir) throws IOException {
        reply("""
                {"prompt_tokens":100,"completion_tokens":10,"total_tokens":110}
                """);
        reply("""
                {"prompt_tokens":201,"completion_tokens":20,"total_tokens":221}
                """);
        Path output = run(dir);
        server.verify();
        var rows = Files.readAllLines(output.resolve("NaiveRAG_QA.jsonl"));
        assertEquals(2, rows.size());
        assertEquals(110, mapper.readTree(rows.get(0)).get("totalTokens").asLong());
        var second = mapper.readTree(rows.get(1));
        assertEquals("会议地点？", second.get("question").asText());
        assertEquals("一楼", second.get("predAnswer").asText());
        assertEquals(1, second.get("llmCalls").asLong());
        assertEquals(221, second.get("totalTokens").asLong());
        var summary = mapper.readTree(output.resolve("NaiveRAG_usage.json").toFile());
        assertEquals(2, summary.get("questions").asInt());
        assertEquals(2, summary.at("/llmCalls/sum").asLong());
        assertEquals(301, summary.at("/promptTokens/sum").asLong());
        assertEquals(30, summary.at("/completionTokens/sum").asLong());
        assertEquals(331, summary.at("/totalTokens/sum").asLong());
        assertEquals(165.5, summary.at("/totalTokens/average").asDouble());
    }

    @Test
    void missingUsageLeavesOnlyCompletedQuestions(@TempDir Path dir) throws IOException {
        reply("""
                {"prompt_tokens":100,"completion_tokens":10,"total_tokens":110}
                """);
        reply("null");
        var error = assertThrows(AssertionError.class, () -> run(dir));
        server.verify();
        assertTrue(error.getMessage().contains("第 2 题"));
        try (var paths = Files.list(dir)) {
            var output = paths.filter(Files::isDirectory).findFirst().orElseThrow();
            assertEquals(1, Files.readAllLines(output.resolve("NaiveRAG_QA.jsonl")).size());
            assertFalse(Files.exists(output.resolve("NaiveRAG_usage.json")));
        }
    }
}
