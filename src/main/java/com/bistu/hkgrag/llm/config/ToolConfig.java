package com.bistu.hkgrag.llm.config;

import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ToolConfig {

    /** 单次问答的工具调用轮数上限；<=0 表示不限制（回滚开关）。 */
    @Value("${HKG-RAG.agent.max-tool-calls:5}")
    private int maxToolCalls;

    @Bean
    public BoundedToolCallingManager toolCallingManager() {
        ToolCallingManager delegate = DefaultToolCallingManager.builder().build();
        return new BoundedToolCallingManager(delegate, maxToolCalls);
    }
}
