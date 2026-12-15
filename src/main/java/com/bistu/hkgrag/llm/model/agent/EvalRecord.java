package com.bistu.hkgrag.llm.model.agent;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

/**
 * 评估指标记录
 */
@Setter
@Getter
@NoArgsConstructor
public class EvalRecord {
    /**
     * 问题来源文件Id
     */
    public String fileId;

    /**
     * 问题类型
     */
    public TestSet.Type type;
    /**
     * 问题
     */
    public String question;
    /**
     * 模型生成答案
     */
    public String predAnswer;
    /**
     * 数据集中标准答案
     */
    public String goldAnswer;
    /**
     * em精确匹配分数
     */
    public boolean em;
    /**
     * f1分数
     */
    public double f1;
    /**
     * 模型答案与真实答案之间最长公共子序列的长度与参考文本长度的比值
     */
    public double rougeL;

    /**
     * 模型答案在正确答案中匹配到的词数/正确答案总词数
     */
    public double recall;

    /**
     * 第 1 轮初始答案（多轮反思前）
     */
    public String initialAnswer;

    /**
     * 每一轮的答案，按轮次顺序；单轮成功时仅 1 个元素
     */
    public List<String> roundAnswers;

    /**
     * 每一轮的评估结论（PASS/FAIL），按轮次顺序
     */
    public List<String> roundVerdicts;

    /**
     * 本题总耗时（毫秒）
     */
    public long totalTimeMs;

    /**
     * 每一轮耗时（毫秒），按轮次顺序
     */
    public List<Long> roundTimeMs;

    /**
     * 本题 LLM 调用次数（含工具循环内部各轮）
     */
    public long llmCalls;

    /**
     * 输入 token 数
     */
    public long promptTokens;

    /**
     * 输出 token 数
     */
    public long completionTokens;

    /**
     * 总 token 数
     */
    public long totalTokens;

}
