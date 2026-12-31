package com.bistu.hkgrag.Service;

import com.bistu.hkgrag.config.PromptConfig;
import com.bistu.hkgrag.llm.agent.QuestionAnalysisAgent.RetrievalPlanResponse;
import com.bistu.hkgrag.llm.agent.Utils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 模型与分词共用同一个 vLLM 服务。预检和推理发送完全相同的 messages，不启用工具、历史或自动重试。 */
final class AblationModel {
    static final int TOTAL = 12_000, PLAN = 512, ANSWER = 1024, EVIDENCE = 4096;
    private final RestClient client;
    private final String model;
    private final PromptConfig prompts;
    private final ObjectMapper mapper;

    static RestClient vllmClient(String url, String key) {
        // 与 AIConfig 中的 Qwen 客户端一致，避免明文 HTTP 的协议升级。
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(30)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMinutes(10));
        return RestClient.builder().requestFactory(factory).baseUrl(url.replaceFirst("/(v1/?)?$", ""))
                .defaultHeaders(h -> h.setBearerAuth(key)).build();
    }

    AblationModel(RestClient client, String model, PromptConfig prompts, ObjectMapper mapper) {
        this.client = client;
        this.model = model;
        this.prompts = prompts;
        this.mapper = mapper;
    }

    record Usage(int promptTokens, int completionTokens) {
        int total() { return promptTokens + completionTokens; }
        Usage plus(Usage other) {
            return new Usage(promptTokens + other.promptTokens, completionTokens + other.completionTokens);
        }
    }
    record Analysis(RetrievalPlanResponse plan, Usage usage) {}
    record Reply(String content, Usage usage) {}

    Analysis analyze(String question) throws JsonProcessingException {
        var prompt = prompts.retrievalPlanPrompt().formatted(question, Utils.buildHistory(List.of()));
        Reply reply = chat(prompt, true, PLAN, TOTAL - ANSWER);
        var plan = mapper.readValue(reply.content(), RetrievalPlanResponse.class);
        if (plan == null || plan.queryType() == null || plan.keywords() == null || plan.topics() == null) {
            throw new IllegalStateException("问题分析结果缺失必要字段");
        }
        return new Analysis(new RetrievalPlanResponse(plan.queryType(), clean(plan.keywords()), clean(plan.topics())),
                reply.usage());
    }

    private static List<String> clean(List<String> values) {
        return values.stream().filter(s -> s != null && !s.isBlank()).map(String::strip).distinct().toList();
    }

    Reply answer(String question, String evidence, Usage planCost) {
        return chat(prompts.intentAnswerPrompt().formatted(question, evidence), false, ANSWER, TOTAL - planCost.total());
    }

    int tokens(String text) {
        return count(Map.of("model", model, "prompt", text, "add_special_tokens", false));
    }

    private int count(Map<String, ?> body) {
        int count = post("/tokenize", body).path("count").asInt(-1);
        if (count <= 0) throw new IllegalStateException("vLLM /tokenize 未返回有效 count");
        return count;
    }

    private Reply chat(String prompt, boolean json, int maxOutput, int remaining) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("model", model);
        request.put("messages", List.of(Map.of("role", "user", "content", prompt)));
        int input = count(request);
        // 两组使用相同输出上限。预算不足时拒绝生成，避免按实验组静默降低输出上限。
        if (input + maxOutput > remaining) {
            throw new IllegalStateException("累计 Token 预算不足，剩余 " + remaining + "，请求需要 " + (input + maxOutput));
        }
        request.put("temperature", 0.0);
        request.put("max_tokens", maxOutput);
        if (json) request.put("response_format", Map.of("type", "json_object"));
        JsonNode response = post("/v1/chat/completions", request);
        JsonNode usage = response.path("usage");
        var cost = new Usage(usage.path("prompt_tokens").asInt(-1), usage.path("completion_tokens").asInt(-1));
        if (cost.promptTokens() != input || cost.completionTokens() <= 0 || cost.completionTokens() > maxOutput
                || cost.total() != usage.path("total_tokens").asInt(-1) || cost.total() > remaining) {
            throw new IllegalStateException("模型 usage 缺失、超预算或与 /tokenize 预检不符，预检 " + input + "，实际 " + usage);
        }
        String content = response.path("choices").path(0).path("message").path("content").asText("");
        if (content.isBlank()) throw new IllegalStateException("模型返回了空答案");
        return new Reply(content, cost);
    }

    private JsonNode post(String path, Map<String, ?> body) {
        // 显式发送定长 UTF-8 JSON，保证服务端能按字节数读取完整请求体。
        byte[] payload;
        try {
            payload = mapper.writeValueAsBytes(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(path + " 请求序列化失败", e);
        }
        JsonNode result = client.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .contentLength(payload.length).body(payload).retrieve().body(JsonNode.class);
        if (result == null) throw new IllegalStateException(path + " 返回空响应");
        return result;
    }
}
