package com.bistu.hkgrag.llm.agent;

import com.bistu.hkgrag.llm.config.TokenUsageTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

@Service
public class MultiAgent {
    private final Logger log = LoggerFactory.getLogger(MultiAgent.class);
    private final QuestionAnalysisAgent questionAnalysisAgent;
    private final RetrievalAgent retrievalAgent;
    private final EvaluationAgent evaluationAgent;
    private static final int MAX_RETRY = 3;

    public MultiAgent(@Autowired QuestionAnalysisAgent questionAnalysisAgent,
                      @Autowired RetrievalAgent retrievalAgent,
                      @Autowired EvaluationAgent evaluationAgent) {
        this.questionAnalysisAgent = questionAnalysisAgent;
        this.retrievalAgent = retrievalAgent;
        this.evaluationAgent = evaluationAgent;
    }

    /**
     * 每轮生成记录
     */
    public record Generation(

            QuestionAnalysisAgent.RetrievalPlanResponse retrievalPlan,

            RetrievalAgent.AnswerResult answerResult,

            EvaluationAgent.EvaluationResult evaluationResult

    ) {
    }

    /**
     * 带运行轨迹的多轮结果，供评估阶段记录每题耗时与各轮答案。
     *
     * @param finalAnswer    最终答案（PASS 轮或最后一轮）
     * @param initialAnswer  第 1 轮初始答案
     * @param roundAnswers   每一轮的答案，按轮次顺序
     * @param roundVerdicts  每一轮的评估结论（PASS/FAIL）
     * @param totalTimeMs    本题总耗时（毫秒）
     * @param roundTimeMs    每一轮耗时（毫秒）
     */
    public record MultiAgentResult(
            String finalAnswer,
            String initialAnswer,
            List<String> roundAnswers,
            List<String> roundVerdicts,
            long totalTimeMs,
            List<Long> roundTimeMs,
            long llmCalls,
            long promptTokens,
            long completionTokens,
            long totalTokens
    ) {
    }

    /**
     * 原有入口保持不变（供 UltraDomainPipeline 等调用）。
     */
    public String testMultiAgent(String question) {
        return testMultiAgentWithTrace(question).finalAnswer();
    }

    /**
     * 带轨迹的多轮执行：记录每题总耗时、每轮答案与评估结论
     */
    public MultiAgentResult testMultiAgentWithTrace(String question) {

        long totalStart = System.currentTimeMillis();
        TokenUsageTracker.start();

        String conversationId =
                java.util.UUID.randomUUID().toString();

        List<Generation> generations = new ArrayList<>();
        List<String> roundAnswers = new ArrayList<>();
        List<String> roundVerdicts = new ArrayList<>();
        List<Long> roundTimeMs = new ArrayList<>();

        for (int round = 1; round <= MAX_RETRY; round++) {
            long roundStart = System.currentTimeMillis();
            log.info("========== 开始第 {} 轮 Agent 执行 ==========", round);

            /**
             * Step1：问题分析智能体
             */
            QuestionAnalysisAgent.RetrievalPlanResponse plan =
                    questionAnalysisAgent.retrievePlan(
                            question,
                            generations
                    );

            log.info("问题分析结果：{}", plan);

            /**
             * Step2：意图解析智能体（自主工具调用）
             */
            RetrievalAgent.AnswerResult answerResult =
                            retrievalAgent.generationAnswer(question,plan,conversationId);

            log.info("答案生成结果：{}", answerResult);

            /**
             * Step3：答案评估智能体
             */
            EvaluationAgent.EvaluationResult evaluationResult =
                    evaluationAgent.evaluate(question, plan, answerResult);

            log.info("答案评估结果：{}", evaluationResult);

            /**
             * 保存本轮记录
             */
            generations.add(
                    new Generation(
                            plan,
                            answerResult,
                            evaluationResult
                    )
            );

            // 记录本轮答案、评估结论与耗时
            roundAnswers.add(answerResult.finalAnswer());
            roundVerdicts.add(String.valueOf(evaluationResult.success()));
            roundTimeMs.add(System.currentTimeMillis() - roundStart);

            /**
             * PASS：直接返回
             */
            if (evaluationResult.success().equals(EvaluationAgent.EvaluationResult.Evaluation.PASS)) {
                log.info("答案评估通过，结束流程");
                return buildResult(answerResult.finalAnswer(), roundAnswers, roundVerdicts, totalStart, roundTimeMs);
            }


            /**
             * FAIL：反思信息已随本轮 evaluationResult 存入 generations，
             * 由 Utils.buildHistory() 在下一轮拼入问题分析提示词，此处仅记录诊断日志
             */
            if (evaluationResult.diagnosis() != null) {
                log.warn("答案评估未通过，诊断类型={}，下轮策略={}",
                        evaluationResult.diagnosis().problemType(),
                        evaluationResult.diagnosis().nextRoundStrategy());
            } else {
                log.warn("答案评估未通过，未返回诊断信息，原因={}", evaluationResult.reason());
            }

        }

        /**
         * 超过最大轮数
         */
        log.error("达到最大反思轮数，返回最后一次结果");

        if (!generations.isEmpty()) {

            Generation lastGeneration =
                    generations.get(generations.size() - 1);

            return buildResult(lastGeneration.answerResult().finalAnswer(),
                    roundAnswers, roundVerdicts, totalStart, roundTimeMs);
        }

        return buildResult("未能成功生成答案", roundAnswers, roundVerdicts, totalStart, roundTimeMs);
    }

    /**
     * 组装带轨迹的结果：initialAnswer 取第 1 轮答案。
     */
    private MultiAgentResult buildResult(String finalAnswer,
                                         List<String> roundAnswers,
                                         List<String> roundVerdicts,
                                         long totalStart,
                                         List<Long> roundTimeMs) {
        String initialAnswer = roundAnswers.isEmpty() ? finalAnswer : roundAnswers.get(0);
        TokenUsageTracker.Snapshot usage = TokenUsageTracker.snapshot();
        TokenUsageTracker.stop();
        return new MultiAgentResult(
                finalAnswer,
                initialAnswer,
                roundAnswers,
                roundVerdicts,
                System.currentTimeMillis() - totalStart,
                roundTimeMs,
                usage.llmCalls(),
                usage.promptTokens(),
                usage.completionTokens(),
                usage.totalTokens()
        );
    }


}
