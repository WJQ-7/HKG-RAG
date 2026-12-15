package com.bistu.hkgrag.llm.config;

import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.model.observation.ModelObservationContext;

/**
 * 逐题 LLM token 与调用次数累加器。
 *
 * <p>通过挂在 {@code qwen7bInsChatClient} 底层的 OpenAiChatModel 的 ObservationRegistry 上，
 * 零侵入地捕获每一次模型调用（包括工具循环内部的每一轮 LLM 调用）的 usage。
 * 评估开始时调用 {@link #start()} 清零，每轮用 {@link #snapshot()} 读取累计值。</p>
 */
public class TokenUsageTracker implements ObservationHandler<ChatModelObservationContext> {

    /** 当前评估线程是否处于统计状态；默认关闭，避免影响预处理等其它调用 */
    private static final ThreadLocal<Boolean> ENABLED = ThreadLocal.withInitial(() -> false);

    private static final ThreadLocal<Accum> ACCUM = ThreadLocal.withInitial(Accum::new);

    /** 本题累计值 */
    private static class Accum {
        long promptTokens = 0;
        long completionTokens = 0;
        long totalTokens = 0;
        long llmCalls = 0;
    }

    /** 快照，供 MultiAgent 写入结果 */
    public record Snapshot(long promptTokens, long completionTokens, long totalTokens, long llmCalls) {
    }

    /** 开始本题统计：清零并启用 */
    public static void start() {
        ACCUM.set(new Accum());
        ENABLED.set(true);
    }

    /** 结束本题统计：关闭（快照已由 snapshot() 取走） */
    public static void stop() {
        ENABLED.set(false);
    }

    /** 读取当前累计快照（不清零） */
    public static Snapshot snapshot() {
        Accum a = ACCUM.get();
        return new Snapshot(a.promptTokens, a.completionTokens, a.totalTokens, a.llmCalls);
    }

    /** 由 ObservationHandler 在每次模型调用结束时回调 */
    @Override
    public void onStop(ChatModelObservationContext context) {
        if (!ENABLED.get()) {
            return;
        }
        ChatResponse response = context.getResponse();
        if (response == null || response.getMetadata() == null) {
            return;
        }
        Usage usage = response.getMetadata().getUsage();
        Accum a = ACCUM.get();
        a.llmCalls++;
        if (usage != null) {
            if (usage.getPromptTokens() != null) {
                a.promptTokens += usage.getPromptTokens();
            }
            if (usage.getCompletionTokens() != null) {
                a.completionTokens += usage.getCompletionTokens();
            }
            if (usage.getTotalTokens() != null) {
                a.totalTokens += usage.getTotalTokens();
            }
        }
    }

    @Override
    public boolean supportsContext(io.micrometer.observation.Observation.Context context) {
        return context instanceof ChatModelObservationContext;
    }
}
