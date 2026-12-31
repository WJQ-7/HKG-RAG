package com.bistu.hkgrag.Service;

import com.bistu.hkgrag.Service.AblationModel.Usage;
import com.bistu.hkgrag.config.PromptConfig;
import com.bistu.hkgrag.dao.milvus.model.DoFile;
import com.bistu.hkgrag.llm.agent.*;
import com.bistu.hkgrag.llm.agent.QuestionAnalysisAgent.RetrievalPlanResponse;
import com.bistu.hkgrag.llm.agent.RetrievalAgent.AnswerResult;
import com.bistu.hkgrag.llm.agent.RetrievalAgent.ToolCallTrace;
import com.bistu.hkgrag.llm.config.TokenUsageTracker;
import com.bistu.hkgrag.llm.service.FixedRetrievalService;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.io.IOException;
import java.util.*;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/** 方案 B 的单轮执行器。保留 RetrievalAgent 的工具、提示词和证据顺序，在测试内显式控制每次决策。 */
final class AdaptiveAblation {
    static final int MAX_TOOLS = 4, MAX_DECISIONS = 4, MAX_ROUNDS = 3;
    private final ChatClient chat;
    private final RetrievalTools tools;
    private final EvidenceStore store;
    private final PromptConfig prompts;
    private final ToIntFunction<String> tokens;
    private final FixedRetrievalService reranker;
    private final ObjectMapper mapper = new ObjectMapper();

    AdaptiveAblation(ChatClient chat, RetrievalTools tools, EvidenceStore store,
                     PromptConfig prompts, ToIntFunction<String> tokens) {
        this(chat, tools, store, prompts, tokens, null);
    }

    AdaptiveAblation(ChatClient chat, RetrievalTools tools, EvidenceStore store,
                     PromptConfig prompts, ToIntFunction<String> tokens, FixedRetrievalService reranker) {
        this.chat = chat;
        this.tools = tools;
        this.store = store;
        this.prompts = prompts;
        this.tokens = tokens;
        this.reranker = reranker;
    }

    record Decision(Usage usage, int requestedTools, int executedTools, List<String> rejectedTools) {
        Decision {
            // 旧断点没有此字段，能成功落盘的旧决策均未遇到白名单拒绝。
            rejectedTools = rejectedTools == null ? List.of() : List.copyOf(rejectedTools);
        }
    }
    record Round(RetrievalPlanResponse plan, Usage analysisUsage, long analysisTimeMs,
                 List<Decision> decisions, String stopReason, int evidenceTokens, boolean truncated,
                 AnswerResult answer, Usage answerUsage, long retrievalTimeMs, long timeMs,
                 @JsonInclude(JsonInclude.Include.NON_NULL) FixedRetrievalService.Result rankedEvidence) {
        Usage usage() {
            var total = analysisUsage.plus(answerUsage);
            for (var decision : decisions) total = total.plus(decision.usage());
            return total;
        }
    }
    record Review(EvaluationAgent.EvaluationResult result, Usage usage, long timeMs) {}

    // 一个独立请求对应一份 usage。若 Spring 配置变更，禁止把漏计的调用写成零成本。
    private record Measured<T>(T value, Usage usage) {}
    private static <T> Measured<T> measure(Supplier<T> action) {
        TokenUsageTracker.start();
        try {
            T value = Objects.requireNonNull(action.get(), "模型未返回结果");
            var s = TokenUsageTracker.snapshot();
            if (s.llmCalls() != 1 || s.promptTokens() <= 0 || s.completionTokens() < 0
                    || s.totalTokens() != s.promptTokens() + s.completionTokens()) {
                throw new IllegalStateException("预期一次 Qwen 请求及有效 usage，实际 " + s);
            }
            return new Measured<>(value, new Usage(Math.toIntExact(s.promptTokens()), Math.toIntExact(s.completionTokens())));
        } finally {
            TokenUsageTracker.stop();
        }
    }

    Round generate(String question, AblationModel.Analysis analysis, long analysisTimeMs) throws IOException {
        long start = System.nanoTime();
        var plan = analysis.plan();
        var allowed = tools.callbacksFor(Objects.requireNonNull(plan.queryType()));
        var messages = new ArrayList<Message>();
        messages.add(new SystemMessage(prompts.systemCOT()));
        messages.add(new UserMessage(prompts.retrievalPrompt().formatted(
                question, plan.queryType(), plan.keywords(), plan.topics())));
        var decisions = new ArrayList<Decision>();
        var traces = new ArrayList<ToolCallTrace>();
        var documents = new ArrayList<DoFile>();
        var other = new StringJoiner("\n\n");
        // 重排仅使用本轮实际调用的工具，不额外执行 M1 的固定检索路径。
        Map<String, List<FixedRetrievalService.Evidence>> candidates = new LinkedHashMap<>();
        String stop = "decision_limit";
        while (decisions.size() < MAX_DECISIONS) {
            // 禁止 Spring 内部自动递归执行，否则无法限制同一条消息中的并行工具调用。
            var decision = measure(() -> chat.prompt().messages(messages)
                    .options(OpenAiChatOptions.builder().temperature(0.0).internalToolExecutionEnabled(false).build())
                    .toolCallbacks(allowed).call().chatResponse().getResult().getOutput());
            var assistant = decision.value();
            var requested = assistant.getToolCalls();
            if (requested.isEmpty()) {
                decisions.add(new Decision(decision.usage(), 0, 0, List.of()));
                stop = "model_stop";
                break;
            }
            int before = traces.size();
            var rejected = new ArrayList<String>();
            var responses = new ArrayList<ToolResponseMessage.ToolResponse>();
            for (var call : requested) {
                if (traces.size() == MAX_TOOLS) break;
                var callback = allowed.stream().filter(c -> c.getToolDefinition().name().equals(call.name()))
                        .findFirst().orElse(null);
                if (callback == null) {
                    // 保持每个 tool_call_id 都有响应。拒绝信息只进入决策历史，不进入答案证据。
                    rejected.add(Objects.toString(call.name(), ""));
                    var names = allowed.stream().map(c -> c.getToolDefinition().name()).toList();
                    String error = mapper.writeValueAsString(Map.of(
                            "error", "当前问题类型未开放该工具，请选择可用工具或结束检索。",
                            "allowedTools", names));
                    responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                    System.out.printf("问题类型 %s，跳过未开放的工具 %s，可用工具 %s%n", plan.queryType(), call.name(), names);
                    continue;
                }
                String data = Objects.requireNonNullElse(callback.call(call.arguments()), "null");
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), data));
                var result = mapper.readValue(data, RetrievalTools.RetrievalResult.class);
                if (result == null) {
                    traces.add(new ToolCallTrace(call.name(), call.arguments(), "", "无命中"));
                    continue;
                }
                traces.add(new ToolCallTrace(call.name(), call.arguments(), result.evidentId(), result.summary()));
                var raw = Objects.requireNonNull(store.get(result.evidentId()), "工具未保存原始证据");
                if (reranker != null) {
                    candidates.computeIfAbsent(call.name(), name -> new ArrayList<>())
                            .addAll(FixedRetrievalService.toolEvidence(call.name(), raw, mapper));
                    continue;
                }
                var files = EvidencePacker.parseFiles(raw);
                if (files != null && !files.isEmpty()) documents.addAll(files);
                else other.add(result.content());
            }
            decisions.add(new Decision(decision.usage(), requested.size(), traces.size() - before, rejected));
            if (traces.size() == MAX_TOOLS) {
                stop = "tool_limit";
                break;
            }
            messages.add(assistant);
            messages.add(ToolResponseMessage.builder().responses(responses).build());
        }

        FixedRetrievalService.Result ranked = null;
        Evidence evidence;
        boolean truncated;
        if (reranker == null) {
            String text = (EvidencePacker.packFiles(documents, 20_000).text() + "\n" + other).strip();
            if (text.isEmpty()) text = "No relevant documents found.";
            evidence = fit(text, tokens);
            truncated = evidence.text().length() < text.length();
        } else {
            ranked = reranker.rerank(question, candidates, AblationModel.EVIDENCE);
            evidence = new Evidence(ranked.text(), ranked.tokens());
            truncated = ranked.evidenceIds().size() < ranked.candidateCount();
            if (!truncated && ranked.evidenceIds().size() == 1) {
                // M1 仅在首条本身超过预算时截断单条证据。
                String first = ranked.evidenceIds().get(0);
                truncated = candidates.values().stream().flatMap(List::stream)
                        .filter(item -> item.id().equals(first)).findFirst().orElseThrow()
                        .text().length() > evidence.text().length();
            }
        }
        long retrievalTime = elapsed(start);
        var answer = measure(() -> chat.prompt().user(prompts.intentAnswerPrompt().formatted(question, evidence.text()))
                .options(OpenAiChatOptions.builder().temperature(0.0).maxTokens(AblationModel.ANSWER).build())
                .call().content());
        if (answer.value().isBlank() || answer.usage().completionTokens() > AblationModel.ANSWER) {
            throw new IllegalStateException("答案为空或输出超预算");
        }
        return new Round(plan, analysis.usage(), analysisTimeMs, decisions, stop, evidence.tokens(),
                truncated, new AnswerResult(question, answer.value(), traces),
                answer.usage(), retrievalTime, analysisTimeMs + elapsed(start), ranked);
    }

    record Evidence(String text, int tokens) {}
    static Evidence fit(String text, ToIntFunction<String> tokens) {
        return fit(text, tokens, AblationModel.EVIDENCE);
    }

    static Evidence fit(String text, ToIntFunction<String> tokens, int budget) {
        if (budget < 0) throw new IllegalArgumentException("证据预算不能为负");
        if (budget == 0 || text.isEmpty()) return new Evidence("", 0);
        int n = tokens.applyAsInt(text);
        if (n <= budget) return new Evidence(text, n);
        int lo = 0, hi = text.codePointCount(0, text.length());
        Evidence best = new Evidence("", 0);
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            String part = text.substring(0, text.offsetByCodePoints(0, mid));
            int size = tokens.applyAsInt(part);
            if (size <= budget) {
                lo = mid;
                best = new Evidence(part, size);
            } else hi = mid;
        }
        return best;
    }

    // 只有显式请求 M3 才执行。与 MultiAgent 的 PASS/FAIL 及历史反馈规则一致。
    List<Review> reflect(String question, List<Round> rounds) throws IOException {
        var evaluator = new EvaluationAgent(chat, store, prompts);
        var planner = new QuestionAnalysisAgent(chat, prompts);
        var history = new ArrayList<MultiAgent.Generation>();
        var reviews = new ArrayList<Review>();
        while (true) {
            var current = rounds.get(rounds.size() - 1);
            long start = System.nanoTime();
            var review = measure(() -> evaluator.evaluate(question, current.plan(), current.answer()));
            var verdict = Objects.requireNonNull(review.value().success(), "缺少评价结论");
            reviews.add(new Review(review.value(), review.usage(), elapsed(start)));
            if (verdict == EvaluationAgent.EvaluationResult.Evaluation.PASS || rounds.size() == MAX_ROUNDS) {
                return reviews;
            }
            history.add(new MultiAgent.Generation(current.plan(), current.answer(), review.value()));
            start = System.nanoTime();
            var plan = measure(() -> planner.retrievePlan(question, history));
            rounds.add(generate(question, new AblationModel.Analysis(plan.value(), plan.usage()), elapsed(start)));
        }
    }

    private static long elapsed(long start) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
