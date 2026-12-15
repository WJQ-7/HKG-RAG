package com.bistu.hkgrag.llm.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolExecutionResult;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;

/**
 * 包装 {@link ToolCallingManager}，限制单次问答内工具调用的轮数。
 */
public class BoundedToolCallingManager implements ToolCallingManager {

    private static final Logger log = LoggerFactory.getLogger(BoundedToolCallingManager.class);

    private final ToolCallingManager delegate;
    private final int maxCalls;
    private final ThreadLocal<Integer> callCount = ThreadLocal.withInitial(() -> 0);

    public BoundedToolCallingManager(ToolCallingManager delegate, int maxCalls) {
        this.delegate = delegate;
        this.maxCalls = maxCalls;
    }

    /** 一次问答开始前调用，计数归零。 */
    public void reset() {
        callCount.set(0);
    }

    /** 一次问答结束后调用，移除线程局部状态。 */
    public void clear() {
        callCount.remove();
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return delegate.resolveToolDefinitions(options);
    }

    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
        int n = callCount.get() + 1;
        callCount.set(n);

        // 未启用限制：完全委托，保持原行为
        if (maxCalls <= 0) {
            return delegate.executeToolCalls(prompt, chatResponse);
        }

        // 超过上限：不再真正执行工具，用当前历史 + returnDirect 让 advisor 结束循环。
        // 正常配置下走不到这里（第 maxCalls 轮已 returnDirect），仅作兜底。
        if (n > maxCalls) {
            log.warn("工具调用轮数已达上限[{}]，强制结束工具循环", maxCalls);
            return new DefaultToolExecutionResult(prompt.getInstructions(), true);
        }

        ToolExecutionResult result = delegate.executeToolCalls(prompt, chatResponse);

        // 达到上限的这一轮：工具照常执行，但标记 returnDirect 结束循环
        if (n >= maxCalls) {
            log.info("工具调用已达上限[{}]轮，本轮结果保留后结束循环", maxCalls);
            return new DefaultToolExecutionResult(result.conversationHistory(), true);
        }
        return result;
    }
}
