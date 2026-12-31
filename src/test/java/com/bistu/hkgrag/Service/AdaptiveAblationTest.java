package com.bistu.hkgrag.Service;

import com.bistu.hkgrag.Service.AblationModel.Usage;
import com.bistu.hkgrag.config.PromptConfig;
import com.bistu.hkgrag.dao.milvus.model.DoEntity;
import com.bistu.hkgrag.dao.milvus.model.DoFile;
import com.bistu.hkgrag.dao.milvus.service.ClusterService;
import com.bistu.hkgrag.dao.milvus.service.EntityService;
import com.bistu.hkgrag.dao.milvus.service.FileService;
import com.bistu.hkgrag.dao.neo4j.service.Neo4jService;
import com.bistu.hkgrag.llm.agent.EvidenceStore;
import com.bistu.hkgrag.llm.agent.QuestionAnalysisAgent.RetrievalPlanResponse;
import com.bistu.hkgrag.llm.agent.RetrievalTools;
import com.bistu.hkgrag.llm.config.TokenUsageTracker;
import com.bistu.hkgrag.llm.service.FixedRetrievalService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.bistu.hkgrag.llm.agent.EvaluationAgent.EvaluationResult.Evaluation.*;
import static com.bistu.hkgrag.llm.agent.QuestionAnalysisAgent.QueryType.SPECIFIC_DETAIL;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 使用真实的 Spring AI 请求转换、用量观察器和工具回调，拦截所有模型及数据库请求。 */
class AdaptiveAblationTest {
    private static final String QUESTION = "考试地点在哪里？";
    private static final String URL = "https://mock.invalid";
    private static final AblationModel.Analysis PLAN = new AblationModel.Analysis(
            new RetrievalPlanResponse(SPECIFIC_DETAIL, List.of("考试"), List.of()), new Usage(100, 10));
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> requests = new ArrayList<>();
    private final EvidenceStore store = new EvidenceStore();
    private final FileService files = mock(FileService.class);
    private final EntityService entities = mock(EntityService.class);
    private final Neo4jService graph = mock(Neo4jService.class);
    private MockRestServiceServer server;
    private AdaptiveAblation agent;
    private ChatClient chat;
    private RetrievalTools tools;

    @BeforeEach
    void setUp() {
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        var api = OpenAiApi.builder().baseUrl(URL).apiKey("offline-test").restClientBuilder(builder).build();
        var registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new TokenUsageTracker());
        var model = OpenAiChatModel.builder().openAiApi(api).observationRegistry(registry)
                .defaultOptions(OpenAiChatOptions.builder().model("offline").build()).build();
        tools = new RetrievalTools(graph, mock(ClusterService.class), entities, files, store);
        ReflectionTestUtils.setField(tools, "topK", 5);
        chat = ChatClient.builder(model).build();
        agent = new AdaptiveAblation(chat, tools, store, new PromptConfig(),
                text -> text.codePointCount(0, text.length()));
    }

    @AfterEach
    void verifyRequests() {
        server.verify();
    }

    private void reply(int input, int output, String text, Map<?, ?>... calls) throws IOException {
        var message = mapper.createObjectNode().put("role", "assistant").put("content", text);
        if (calls.length > 0) message.set("tool_calls", mapper.valueToTree(calls));
        var body = Map.of("id", "mock", "model", "offline", "object", "chat.completion", "created", 1,
                "choices", List.of(Map.of("index", 0, "message", message,
                        "finish_reason", calls.length > 0 ? "tool_calls" : "stop")),
                "usage", Map.of("prompt_tokens", input, "completion_tokens", output, "total_tokens", input + output));
        server.expect(requestTo(URL + "/v1/chat/completions")).andExpect(request ->
                requests.add(mapper.readTree(((MockClientHttpRequest) request).getBodyAsBytes())))
                .andRespond(withSuccess(mapper.writeValueAsString(body), MediaType.APPLICATION_JSON));
    }

    private static Map<?, ?> search(String query) {
        return Map.of("id", query, "type", "function", "function",
                Map.of("name", "searchFileByQuery", "arguments", "{\"query\":\"" + query + "\"}"));
    }

    @Test
    void initialAnswerCountsEveryDecisionButExcludesPassReview() throws IOException {
        var entity = new DoEntity();
        entity.setEntityId("e");
        when(entities.hybridSearchEntityList(List.of("考试"), 5)).thenReturn(List.of(entity));
        when(graph.findNodeByEntitiesId(List.of("e"))).thenReturn(List.of(Map.of("entityName", "英语考试")));
        when(files.vectorSearchByContent("q", 5)).thenReturn(List.of(new DoFile("f", "c", "通知", "新地点一楼")));
        reply(200, 20, null, search("q"), Map.of("id", "e", "type", "function", "function",
                Map.of("name", "searchEntityByName", "arguments", "{\"names\":[\"考试\"]}")));
        reply(300, 3, "决策文本");
        reply(400, 40, "一楼");
        reply(500, 50, "{\"success\":\"PASS\",\"reason\":\"正确\"}");

        var first = agent.generate(QUESTION, PLAN, 10);
        assertEquals(3, requests.size());
        assertEquals(new Usage(1000, 73), first.usage());
        assertEquals("model_stop", first.stopReason());
        assertEquals(2, first.decisions().size());
        assertEquals(2, first.decisions().get(0).executedTools());
        var traces = first.answer().toolCalls();
        assertEquals(2, traces.size());
        assertTrue(store.get(traces.get(0).evidenceId()).contains("新地点一楼"));
        assertTrue(store.get(traces.get(1).evidenceId()).contains("英语考试"));
        var history = requests.get(1).get("messages");
        assertEquals("q", history.get(3).get("tool_call_id").asText());
        assertEquals("e", history.get(4).get("tool_call_id").asText());
        var prompt = requests.get(2).at("/messages/0/content").asText();
        assertTrue(prompt.contains("新地点一楼") && prompt.contains("英语考试"));
        assertFalse(prompt.contains("决策文本"));
        assertEquals(AblationModel.ANSWER, requests.get(2).get("max_tokens").asInt());
        assertEquals("一楼", first.answer().finalAnswer());

        var rounds = new ArrayList<>(List.of(first));
        var reviews = agent.reflect(QUESTION, rounds);
        assertEquals(1, rounds.size());
        assertEquals(1, reviews.size());
        assertEquals(PASS, reviews.get(0).result().success());
        assertEquals(new Usage(500, 50), reviews.get(0).usage());
        assertEquals(new Usage(1000, 73), first.usage());
    }

    @Test
    void rerankUsesOnlyAdaptiveHitsPreservesDecisionsAndPacksRelevantEntityFirst() throws IOException {
        var entity = new DoEntity();
        entity.setEntityId("e");
        when(entities.hybridSearchEntityList(List.of("考试"), 5)).thenReturn(List.of(entity));
        when(graph.findNodeByEntitiesId(List.of("e"))).thenReturn(List.of(
                Map.of("entityId", "e", "entityName", "考场", "entityDescription", "一楼", "fileId", "private-id")));
        when(files.vectorSearchByContent(anyString(), eq(5))).thenReturn(
                List.of(new DoFile("f", "c", "旧通知", "干扰".repeat(2500))));
        var vectors = mock(EmbeddingModel.class);
        when(vectors.embed(QUESTION)).thenReturn(new float[]{1, 0});
        when(vectors.embed(anyList())).thenAnswer(invocation -> {
            List<String> batch = invocation.getArgument(0);
            assertEquals(2, batch.size());
            return batch.stream().map(s -> s.contains("一楼") ? new float[]{1, 0} : new float[]{0, 1}).toList();
        });
        var ranker = new FixedRetrievalService(entities, graph, files, mock(ClusterService.class),
                vectors, String::length);
        var rankedAgent = new AdaptiveAblation(chat, tools, store, new PromptConfig(), String::length, ranker);
        reply(200, 20, null, search("a"), search("b"), Map.of("id", "e", "type", "function", "function",
                Map.of("name", "searchEntityByName", "arguments", "{\"names\":[\"考试\"]}")));
        reply(300, 3, "结束");
        reply(400, 40, "一楼");
        var round = rankedAgent.generate(QUESTION, PLAN, 10);
        assertEquals(new Usage(1000, 73), round.usage());
        assertEquals(3, round.answer().toolCalls().size());
        var result = round.rankedEvidence();
        assertEquals(2, result.candidateCount());
        assertEquals(List.of("entity:e"), result.evidenceIds());
        assertEquals("考场 | 一楼", result.text());
        assertEquals(result.text().length(), round.evidenceTokens());
        assertTrue(round.truncated());
        assertEquals(new PromptConfig().intentAnswerPrompt().formatted(QUESTION, result.text()),
                requests.get(2).at("/messages/0/content").asText());
        assertEquals(round, mapper.readValue(mapper.writeValueAsBytes(round), AdaptiveAblation.Round.class));
        verify(files, times(2)).vectorSearchByContent(anyString(), eq(5));
        verify(vectors).embed(QUESTION);
    }

    @Test
    void topicAndMultiHopToolsProvideSeparateRankableEvidence() throws IOException {
        var topic = FixedRetrievalService.toolEvidence("searchFileByTopic", """
                {"clusters":[{"clusterId":"t","clusterName":"考试","description":"安排"}],
                 "files":[{"fileId":"f","chunkId":"c","fileName":"通知","content":"正文"}]}
                """, mapper);
        assertEquals(List.of("cluster:t", "chunk:f/c"), topic.stream().map(FixedRetrievalService.Evidence::id).toList());
        var multi = FixedRetrievalService.toolEvidence("getEntityTriples", """
                {"matchedEntities":[{"entityId":"e","entityName":"考场"}],
                 "triples":[{"sourceId":"e","targetId":"b","relationType":"位于","sourceName":"考场","targetName":"一楼"}]}
                """, mapper);
        assertEquals(List.of("考场", "考场 — 位于 — 一楼"),
                multi.stream().map(FixedRetrievalService.Evidence::text).toList());
    }

    private static Map<?, ?> topic(String id) {
        return Map.of("id", id, "type", "function", "function", Map.of(
                "name", "searchFileByTopic", "arguments", "{\"relatedTopics\":[\"考试\"],\"query\":\"q\"}"));
    }

    @Test
    void rejectsDisallowedToolWithoutDroppingValidSiblingsOrEvidence() throws IOException {
        when(files.vectorSearchByContent("q", 5)).thenReturn(List.of(new DoFile("f", "c", "通知", "新地点一楼")));
        reply(200, 20, null, search("q"), topic("denied"), search("b"));
        reply(300, 3, "结束");
        reply(400, 40, "一楼");

        var round = agent.generate(QUESTION, PLAN, 10);
        var first = round.decisions().get(0);
        assertEquals(3, first.requestedTools());
        assertEquals(2, first.executedTools());
        assertEquals(List.of("searchFileByTopic"), first.rejectedTools());
        assertEquals(2, round.answer().toolCalls().size());
        assertEquals(new Usage(1000, 73), round.usage());
        verify(files).vectorSearchByContent("b", 5);
        var history = requests.get(1).get("messages");
        assertEquals("denied", history.get(4).get("tool_call_id").asText());
        var error = mapper.readTree(history.get(4).get("content").asText());
        assertTrue(error.has("error"));
        assertTrue(error.get("allowedTools").toString().contains("searchFileByQuery"));
        assertEquals("b", history.get(5).get("tool_call_id").asText());
        var prompt = requests.get(2).at("/messages/0/content").asText();
        assertTrue(prompt.contains("新地点一楼"));
        assertFalse(prompt.contains("未开放"));
    }

    @Test
    void repeatedDisallowedRequestsStillConsumeDecisionBudgetButNoToolBudget() throws IOException {
        for (int i = 0; i < 4; i++) reply(200, 20, null, topic("denied-" + i));
        reply(400, 40, "无证据");
        var round = agent.generate(QUESTION, PLAN, 10);
        assertEquals("decision_limit", round.stopReason());
        assertEquals(4, round.decisions().size());
        assertTrue(round.decisions().stream().allMatch(d -> d.executedTools() == 0 && d.rejectedTools().size() == 1));
        assertTrue(round.answer().toolCalls().isEmpty());
        assertTrue(store.store.isEmpty());
        assertEquals(new Usage(1300, 130), round.usage());
        verifyNoInteractions(files, entities, graph);
    }

    @Test
    void oldDecisionCheckpointsRemainReadable() throws IOException {
        var old = mapper.readValue("""
                {"usage":{"promptTokens":10,"completionTokens":2},"requestedTools":1,"executedTools":1}
                """, AdaptiveAblation.Decision.class);
        assertEquals(List.of(), old.rejectedTools());
        assertEquals(1, old.executedTools());
    }

    @Test
    void toolLimitCountsIndividualCallsAndCapsEvidenceBeforeAnswering() throws IOException {
        when(files.vectorSearchByContent(anyString(), eq(5))).thenReturn(
                List.of(new DoFile("f", "c", "通知", "𠮷".repeat(4500))));
        reply(200, 20, null, search("a"), search("b"), search("c"));
        reply(300, 30, null, search("d"), search("e"));
        reply(400, 40, "一楼");

        var round = agent.generate(QUESTION, PLAN, 10);
        assertEquals("tool_limit", round.stopReason());
        assertEquals(4, round.answer().toolCalls().size());
        assertEquals(2, round.decisions().get(1).requestedTools());
        assertEquals(1, round.decisions().get(1).executedTools());
        verify(files, times(4)).vectorSearchByContent(anyString(), eq(5));
        verify(files, never()).vectorSearchByContent("e", 5);
        assertTrue(round.truncated());
        assertEquals(4096, round.evidenceTokens());
        assertFalse(requests.get(2).at("/messages/0/content").asText().contains("�"));
    }

    @Test
    void failedReviewFeedsBackIntoNextPlanWithoutOverwritingInitialAnswer() throws IOException {
        reply(200, 20, null, search("a"));
        reply(300, 3, "结束");
        reply(400, 40, "未知");
        reply(500, 50, "{\"success\":\"FAIL\",\"reason\":\"缺少考场信息\"}");
        reply(600, 60, "{\"queryType\":\"SPECIFIC_DETAIL\",\"keywords\":[\"考场\"],\"topics\":[]}");
        reply(700, 70, null, search("b"));
        reply(800, 3, "结束");
        reply(900, 90, "二楼");
        reply(1000, 100, "{\"success\":\"PASS\",\"reason\":\"已找到考场\"}");
        when(files.vectorSearchByContent("b", 5)).thenReturn(List.of(new DoFile("f", "c", "通知", "考场二楼")));

        var rounds = new ArrayList<>(List.of(agent.generate(QUESTION, PLAN, 10)));
        var reviews = agent.reflect(QUESTION, rounds);
        assertEquals(2, rounds.size());
        assertEquals(FAIL, reviews.get(0).result().success());
        assertEquals(PASS, reviews.get(1).result().success());
        assertTrue(requests.get(4).at("/messages/0/content").asText().contains("缺少考场信息"));
        assertEquals("未知", rounds.get(0).answer().finalAnswer());
        assertEquals("二楼", rounds.get(1).answer().finalAnswer());
        assertEquals(new Usage(3000, 223), rounds.get(1).usage());
    }
}
