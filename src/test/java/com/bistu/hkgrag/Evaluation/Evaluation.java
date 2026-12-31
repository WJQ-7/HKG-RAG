package com.bistu.hkgrag.Evaluation;

import com.bistu.hkgrag.config.PromptConfig;
import com.bistu.hkgrag.llm.agent.MultiAgent;
import com.bistu.hkgrag.llm.agent.TestAgent;
import com.bistu.hkgrag.llm.config.TokenUsageTracker;
import com.bistu.hkgrag.llm.evaluation.AssessService;
import com.bistu.hkgrag.llm.evaluation.EvaluationUtils;
import com.bistu.hkgrag.llm.evaluation.Evaluator;
import com.bistu.hkgrag.llm.evaluation.Evaluator.EvalSummary;
import com.bistu.hkgrag.llm.model.agent.EvalRecord;
import com.bistu.hkgrag.llm.model.agent.TestSet;
import com.bistu.hkgrag.llm.service.BaseLineService;
import com.bistu.hkgrag.preprocess.utils.TextUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

@SpringBootTest
public class Evaluation {
    private static final Logger log = LoggerFactory.getLogger(Evaluation.class);
    private final MultiAgent multiAgent;
    private final BaseLineService baseLineService;
    private final AssessService assessService;
    private final TestAgent testAgent;
    @Autowired private PromptConfig promptConfig;

    public Evaluation(@Autowired MultiAgent multiAgent,
                      @Autowired BaseLineService baseLineService,
                      @Autowired AssessService assessService,
                      @Autowired TestAgent testAgent) {
        this.multiAgent = multiAgent;
        this.baseLineService = baseLineService;
        this.assessService = assessService;
        this.testAgent = testAgent;
    }

    // ==================== 分层抽样：5 个数据集共抽 200 条（供人工标注 4 个指标） ====================

    /** 抽样随机种子：固定即可复现；改一个值就能得到另一组样本 */
    private static final long SAMPLE_SEED = 42L;

    /**
     * 目标抽样问题条数
     * 200 题 × 5 种方法 = 1000 份答案，对应人工标注的 1000 条样本
     */
    private static final int SAMPLE_TOTAL = 200;

    /**
     * 分层分配策略
     * false：按比例分配（Hamilton 最大余数法）——各层抽样比一致，保留数据集原始规模分布
     * true ：等额分配（每层约 SAMPLE_TOTAL / 层数 条）——各领域权重相同，适合跨领域横向对比
     */
    private static final boolean EQUAL_ALLOCATION = true;

    /**
     * 分层抽样：从 5 个数据集中共抽取 SAMPLE_TOTAL 条问题，作为统一评估集
     * <p>
     * 流程：
     * 1. 逐层读取 jsonl（UltraDomain 的 answer 是数组，统一拼接成字符串）
     * 2. 层内按 question 去重（保留首次出现），得到每层候选池
     * 3. 按层规模分配名额（等额 / 比例），层内用固定种子洗牌后取前 k 条并保持原始顺序
     * 4. 输出：只写一份合并的 SAMPLE_TOTAL 条 jsonl，抽样明细打到日志
     * <p>
     * 可复现性：同一份数据 + 同一个 SAMPLE_SEED 必然得到同一组问题；
     * 每层使用由 SAMPLE_SEED 派生的独立种子，增删其它层不会改变本层已抽中的结果。
     */
    @Test
    @Order(0)
    public void sampleQA() {
        try {
            // 待抽样数据集与输出路径（层名 -> jsonl，顺序即输出顺序，也是余数并列时的优先级）
            String datasetRoot = "src/main/resources/data/datasets/";
            String outputPath = datasetRoot + "Sampled/Eval" + SAMPLE_TOTAL + ".jsonl";
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("BISTU", datasetRoot + "BISTU-OfficeQA/rebuild_bistu.jsonl");
            sources.put("agriculture", datasetRoot + "UltraDomain/agriculture/Agri_QA.jsonl");
            sources.put("cs", datasetRoot + "UltraDomain/cs/Cs_QA.jsonl");
            sources.put("legal", datasetRoot + "UltraDomain/legal/Legal_QA.jsonl");
            sources.put("mix", datasetRoot + "UltraDomain/mix/Mix_QA.jsonl");

            List<String> strata = new ArrayList<>(sources.keySet());

            // Step1-2: 逐层读取 + 层内去重
            List<List<TestSet>> pools = new ArrayList<>();
            List<Integer> rawCounts = new ArrayList<>();
            int[] sizes = new int[strata.size()];
            for (int i = 0; i < strata.size(); i++) {
                String name = strata.get(i);
                List<Map<String, Object>> rows = readRawQa(sources.get(name));
                Map<String, TestSet> distinct = new LinkedHashMap<>();
                for (Map<String, Object> row : rows) {
                    TestSet set = toTestSet(row);
                    set.setSource(name); // 记录来源层，便于审稿时分领域统计
                    if (set.getQuestion() == null || set.getQuestion().isBlank()) {
                        continue;
                    }
                    distinct.putIfAbsent(set.getQuestion().trim(), set);
                }
                pools.add(new ArrayList<>(distinct.values()));
                rawCounts.add(rows.size());
                sizes[i] = distinct.size();
                log.info("[抽样] {}: 原始 {} 条，去重后 {} 条", name, rows.size(), distinct.size());
            }

            // Step3: 分配名额 + 层内抽样
            int[] quota = allocateQuota(sizes, SAMPLE_TOTAL, EQUAL_ALLOCATION);
            List<TestSet> merged = new ArrayList<>(SAMPLE_TOTAL);
            StringBuilder plan = new StringBuilder();
            plan.append("分层抽样明细\n")
                    .append("目标条数 = ").append(SAMPLE_TOTAL)
                    .append("，种子 = ").append(SAMPLE_SEED)
                    .append("，策略 = ").append(EQUAL_ALLOCATION ? "等额分配" : "按比例分配(Hamilton最大余数法)")
                    .append('\n')
                    .append(String.format("%-14s %10s %10s %10s %8s%n",
                            "数据集", "原始条数", "去重条数", "抽样条数", "抽样比"));

            for (int i = 0; i < strata.size(); i++) {
                String name = strata.get(i);
                List<TestSet> pool = pools.get(i);
                int k = quota[i];

                List<Integer> indexes = new ArrayList<>(pool.size());
                for (int j = 0; j < pool.size(); j++) {
                    indexes.add(j);
                }
                Collections.shuffle(indexes, new Random(SAMPLE_SEED * 1000 + i));
                List<Integer> picked = new ArrayList<>(indexes.subList(0, k));
                Collections.sort(picked); // 输出保持层内原始顺序，便于人工核对

                List<TestSet> sampled = new ArrayList<>(k);
                for (int idx : picked) {
                    sampled.add(pool.get(idx));
                }
                merged.addAll(sampled);

                double ratio = pool.isEmpty() ? 0.0 : (double) k / pool.size();
                plan.append(String.format("%-14s %10d %10d %10d %7.2f%%%n",
                        name, rawCounts.get(i), pool.size(), k, ratio * 100));
                log.info("[抽样] {}: 抽中 {}/{} 条", name, k, pool.size());
            }

            // Step4: 写合并样本（明细只打到日志）
            TextUtils.writeJsonl(outputPath, merged);
            plan.append("合计抽样 ").append(merged.size()).append(" 条\n");
            plan.append("合并样本：").append(outputPath).append("\n");

            log.info("========== 分层抽样完成，共 {} 条，输出文件 {} ==========", merged.size(), outputPath);
            log.info("\n{}", plan);
            Assertions.assertEquals(SAMPLE_TOTAL, merged.size(), "抽样总条数不等于目标值");
        } catch (Exception e) {
            log.error("分层抽样失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 读取 jsonl 为通用 Map（兼容 answer 为字符串或数组的两种数据集格式）
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<Map<String, Object>> readRawQa(String path) {
        List<Map> rows = TextUtils.readJsonlToList(path, Map.class);
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Map row : rows) {
            result.add(row);
        }
        return result;
    }

    /**
     * 原始 Map -> TestSet（统一字段，保证输出可被 TestSet/EvalRecord 直接复用）
     */
    private static TestSet toTestSet(Map<String, Object> row) {
        TestSet set = new TestSet();
        set.setQuestion(str(row.get("question")));

        Object answer = row.get("answer");
        if (answer instanceof List<?> list) {
            List<String> parts = new ArrayList<>(list.size());
            for (Object item : list) {
                parts.add(str(item));
            }
            set.setAnswer(String.join("; ", parts));
        } else {
            set.setAnswer(str(answer));
        }

        Object fileId = row.containsKey("fileId") ? row.get("fileId") : row.get("context_id");
        set.setFileId(str(fileId));
        set.setAccording(str(row.get("according")));
        set.setType(parseType(row.get("type")));
        return set;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static TestSet.Type parseType(Object raw) {
        String name = str(raw).trim();
        for (TestSet.Type type : TestSet.Type.values()) {
            if (type.name().equalsIgnoreCase(name)) {
                return type;
            }
        }
        return TestSet.Type.SINGLE_HOP; // UltraDomain 未标注类型，默认按单跳处理
    }

    /**
     * 按各层候选池规模分配抽样名额
     *
     * @param sizes           各层候选池大小
     * @param total           目标抽样总数
     * @param equalAllocation true=等额分配，false=按比例分配（最大余数法）
     * @return 各层名额
     */
    private static int[] allocateQuota(int[] sizes, int total, boolean equalAllocation) {
        int n = sizes.length;
        int[] quota = new int[n];

        if (equalAllocation) {
            int base = total / n;
            int left = total - base * n;
            for (int i = 0; i < n; i++) {
                quota[i] = base;
            }
            for (int i = 0; i < left; i++) {
                quota[i % n]++;
            }
            return trimToCapacity(quota, sizes);
        }

        int sum = Arrays.stream(sizes).sum();
        double[] remainder = new double[n];
        int allocated = 0;
        for (int i = 0; i < n; i++) {
            double exact = sum == 0 ? 0.0 : (double) total * sizes[i] / sum;
            quota[i] = (int) Math.floor(exact);
            remainder[i] = exact - quota[i];
            allocated += quota[i];
        }

        // 剩余名额按余数从大到小分配；余数相同则层号小的优先，保证结果可复现
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> {
            int cmp = Double.compare(remainder[b], remainder[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });

        int left = total - allocated;
        boolean progress = true;
        while (left > 0 && progress) {
            progress = false;
            for (int idx : order) {
                if (left > 0 && quota[idx] < sizes[idx]) {
                    quota[idx]++;
                    left--;
                    progress = true;
                }
            }
        }
        return trimToCapacity(quota, sizes);
    }

    /**
     * 名额超过层容量时，把超出部分让给仍有余量的层
     */
    private static int[] trimToCapacity(int[] quota, int[] sizes) {
        int overflow = 0;
        for (int i = 0; i < quota.length; i++) {
            if (quota[i] > sizes[i]) {
                overflow += quota[i] - sizes[i];
                quota[i] = sizes[i];
            }
        }
        while (overflow > 0) {
            boolean moved = false;
            for (int i = 0; i < quota.length && overflow > 0; i++) {
                if (quota[i] < sizes[i]) {
                    quota[i]++;
                    overflow--;
                    moved = true;
                }
            }
            if (!moved) {
                log.warn("候选池总量不足，仍有 {} 个名额无法分配", overflow);
                break;
            }
        }
        return quota;
    }

    // ==================== 人工标注材料：SAMPLE_TOTAL 题 × 5 方法 ====================

    /** 参与人工标注的方法（与数据集目录下 {method}_QA.jsonl 对应） */
    private static final String[] ANNOTATION_METHODS = {"NaiveRAG", "GraphRAG", "LightRAG", "LeanRAG", "HKGRAG"};

    /** LLM 评委重复评分次数（{method}_LLMAssess_detail-{1..JUDGE_RUNS}.jsonl） */
    private static final int JUDGE_RUNS = 5;

    /** LLM 评委的四个维度字段 */
    private static final String[] JUDGE_KEYS = {"contentComprehensiveness", "empowerment", "diversity", "overall"};

    /** 人工标注维度：评委四维 + 正确性（用于检验"评分是否反映答案是否正确"） */
    private static final String[] HUMAN_KEYS = {"comprehensiveness", "empowerment", "diversity", "overall", "correctness"};

    /** 一行待标注记录 */
    private record AnnotationRow(String dataset, String question, String gold, String method,
                                 String pred, double[] judgeScores) {}

    /**
     * 生成人工标注材料：SAMPLE_TOTAL 题（分层按比例）× 5 种方法 = 1000 行
     * <p>
     * 只需抽样结果 + 已有的 {method}_QA.jsonl / {method}_LLMAssess_detail-*.jsonl，不重跑模型。
     * 输出 3 个文件到 Sampled/：
     * 1. annotation_sheet.csv —— 盲标表（id / dataset / question / reference_answer / pred_answer + 5 个空列），
     * 不含方法名与评委分数，且行序用固定种子打乱，避免先入为主；
     * 2. annotation_key.csv —— 答案键（id -> method 和 5 次评委均分），标注完成后回连；
     * 3. annotation_README.txt —— 标注规则（与评委提示词同一套 1-10 分细则）。
     * <p>
     * 标注者看到的信息与 LLM 评委完全一致：问题 + 候选答案 + 参考答案。
     */
    @Test
    @Order(0)
    public void buildAnnotationSheet() {
        String datasetRoot = "src/main/resources/data/datasets/";
        String outputDir = datasetRoot + "Sampled/";
        String samplePath = outputDir + "Eval" + SAMPLE_TOTAL + ".jsonl";

        try {
            List<Map<String, Object>> sample = readRawQa(samplePath);
            if (sample.isEmpty()) {
                log.error("抽样文件为空或不存在：{}，请先运行 sampleQA()", samplePath);
                return;
            }

            // 数据集 -> 已生成答案与评委明细的目录
            Map<String, String> methodDirs = new LinkedHashMap<>();
            methodDirs.put("BISTU", "Bistu353/");
            methodDirs.put("agriculture", "UltraDomain/agriculture/");
            methodDirs.put("cs", "UltraDomain/cs/");
            methodDirs.put("legal", "UltraDomain/legal/");
            methodDirs.put("mix", "UltraDomain/mix/");

            // 数据集 -> 原始 QA 文件（题面归属回查；BISTU 的原始题在 BISTU-OfficeQA，答案在 Bistu353）
            Map<String, String> rawPaths = new LinkedHashMap<>();
            rawPaths.put("BISTU", "BISTU-OfficeQA/rebuild_bistu.jsonl");
            rawPaths.put("agriculture", "UltraDomain/agriculture/Agri_QA.jsonl");
            rawPaths.put("cs", "UltraDomain/cs/Cs_QA.jsonl");
            rawPaths.put("legal", "UltraDomain/legal/Legal_QA.jsonl");
            rawPaths.put("mix", "UltraDomain/mix/Mix_QA.jsonl");

            // 题面 -> 所属数据集（抽样文件里没有数据集字段，按原数据顺序回查）
            Map<String, String> datasetOfQuestion = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : rawPaths.entrySet()) {
                for (Map<String, Object> row : readRawQa(datasetRoot + entry.getValue())) {
                    String q = str(row.get("question")).trim();
                    if (!q.isEmpty()) {
                        datasetOfQuestion.putIfAbsent(q, entry.getKey());
                    }
                }
            }

            List<AnnotationRow> rows = new ArrayList<>(sample.size() * ANNOTATION_METHODS.length);
            int missingPred = 0;
            int missingJudge = 0;

            // 逐方法、逐数据集一次性载入答案与 5 次评委明细（避免 200×5 次重复读盘）
            Map<String, MethodData> dataCache = new HashMap<>();

            for (String method : ANNOTATION_METHODS) {
                for (Map.Entry<String, String> entry : methodDirs.entrySet()) {
                    String dataset = entry.getKey();
                    String dir = datasetRoot + entry.getValue();

                    List<Map<String, Object>> qa = readRawQa(dir + method + "_QA.jsonl");
                    Map<String, Integer> indexByQuestion = new HashMap<>();
                    for (int i = 0; i < qa.size(); i++) {
                        String q = str(qa.get(i).get("question")).trim();
                        if (!q.isEmpty()) {
                            indexByQuestion.putIfAbsent(q, i);
                        }
                    }

                    List<List<Map<String, Object>>> runs = new ArrayList<>(JUDGE_RUNS);
                    for (int j = 1; j <= JUDGE_RUNS; j++) {
                        List<Map<String, Object>> run = readRawQa(dir + method + "_LLMAssess_detail-" + j + ".jsonl");
                        if (run.size() != qa.size()) {
                            log.warn("[标注] {}{} 第 {} 次评分 {} 行，与答案 {} 行不一致（明细需先按 QA 顺序重排）",
                                    dir, method, j, run.size(), qa.size());
                        }
                        runs.add(run);
                    }
                    dataCache.put(dataset + "|" + method, new MethodData(indexByQuestion, qa, runs));
                    log.info("[标注] 已载入 {} | {}：答案 {} 条，评分 {} 次", dataset, method, qa.size(), JUDGE_RUNS);
                }
            }

            for (Map<String, Object> sampleRow : sample) {
                String question = str(sampleRow.get("question")).trim();
                String gold = str(sampleRow.get("answer"));
                String dataset = datasetOfQuestion.get(question);
                if (dataset == null) {
                    log.warn("[标注] 题面未匹配到数据集，跳过：{}", question);
                    continue;
                }

                for (String method : ANNOTATION_METHODS) {
                    MethodData data = dataCache.get(dataset + "|" + method);
                    if (data == null) {
                        missingPred++;
                        continue;
                    }
                    Integer index = data.indexByQuestion().get(question);
                    if (index == null) {
                        log.warn("[标注] {} | {} 缺少该题答案", dataset, method);
                        missingPred++;
                        continue;
                    }

                    String pred = str(data.qa().get(index).get("predAnswer"));
                    double[] judge = new double[JUDGE_KEYS.length];
                    for (int k = 0; k < JUDGE_KEYS.length; k++) {
                        judge[k] = meanScore(data, index, JUDGE_KEYS[k]);
                        if (Double.isNaN(judge[k])) {
                            missingJudge++;
                        }
                    }
                    rows.add(new AnnotationRow(dataset, question, gold, method, pred, judge));
                }
            }

            // 打乱行序（固定种子，仍可复现），确保方法与数据集相邻不规律，便于盲标
            Collections.shuffle(rows, new Random(SAMPLE_SEED));

            List<String> blind = new ArrayList<>(rows.size() + 1);
            List<String> key = new ArrayList<>(rows.size() + 1);

            StringBuilder blindHeader = new StringBuilder("id,dataset,question,reference_answer,pred_answer");
            for (String k : HUMAN_KEYS) {
                blindHeader.append(',').append(k);
            }
            blindHeader.append(",notes");
            blind.add(blindHeader.toString());

            StringBuilder keyHeader = new StringBuilder("id,dataset,method");
            for (String k : JUDGE_KEYS) {
                keyHeader.append(",judge_").append(k);
            }
            keyHeader.append(",judge_runs");
            key.add(keyHeader.toString());

            for (int i = 0; i < rows.size(); i++) {
                AnnotationRow row = rows.get(i);
                String id = String.format("S%04d", i + 1);

                StringBuilder line = new StringBuilder();
                line.append(id).append(',')
                        .append(csv(row.dataset())).append(',')
                        .append(csv(row.question())).append(',')
                        .append(csv(row.gold())).append(',')
                        .append(csv(row.pred()));
                for (int k = 0; k < HUMAN_KEYS.length; k++) {
                    line.append(',');
                }
                blind.add(line.append(", ").toString());

                StringBuilder keyLine = new StringBuilder();
                keyLine.append(id).append(',')
                        .append(csv(row.dataset())).append(',')
                        .append(csv(row.method()));
                for (double score : row.judgeScores()) {
                    keyLine.append(',').append(Double.isNaN(score) ? "" : String.format("%.2f", score));
                }
                keyLine.append(',').append(JUDGE_RUNS);
                key.add(keyLine.toString());
            }



            log.info("========== 人工标注材料已生成：{} 行（{} 题 × {} 方法），缺答案 {}，缺评分 {} ==========",
                    rows.size(), sample.size(), ANNOTATION_METHODS.length, missingPred, missingJudge);
            log.info("盲标表：{}annotation_sheet.csv；答案键：{}annotation_key.csv", outputDir, outputDir);
            Assertions.assertEquals(sample.size() * ANNOTATION_METHODS.length, rows.size(), "标注行数不足");
        } catch (Exception e) {
            log.error("生成人工标注材料失败: {}", e.getMessage(), e);
        }
    }

    /** 单个 (数据集, 方法) 的答案与评分缓存：题面 -> 行号、答案行、5 次评分明细 */
    private record MethodData(Map<String, Integer> indexByQuestion,
                              List<Map<String, Object>> qa,
                              List<List<Map<String, Object>>> runs) {}

    /**
     * 取某题某维度在 JUDGE_RUNS 次评分上的均值（NaN 表示该题没有可用评分）
     * 明细文件与 {method}_QA.jsonl 行序一致，因此按行号对齐
     */
    private static double meanScore(MethodData data, int index, String key) {
        double sum = 0;
        int count = 0;
        for (List<Map<String, Object>> run : data.runs()) {
            if (index >= run.size()) {
                continue;
            }
            Object metric = run.get(index).get(key);
            if (metric instanceof Map<?, ?> map && map.get("score") instanceof Number number) {
                sum += number.doubleValue();
                count++;
            }
        }
        return count == 0 ? Double.NaN : sum / count;
    }

    /** CSV 字段转义：含逗号/引号/换行时用双引号包裹 */
    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        String v = value.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ');
        if (v.contains(",") || v.contains("\"") || v.contains(" ")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }


    @Test
    @Order(1)
    public void NaiveRAGQA() throws IOException {
        Path input = Path.of("src/main/resources/data/datasets/BISTU-OfficeQA/rebuild_bistu.jsonl");
        runNaiveRAG(input, baseLineService);
    }

    static Path runNaiveRAG(Path input, BaseLineService service) throws IOException {
        var mapper = new ObjectMapper();
        var questions = new ArrayList<TestSet>();
        for (String line : Files.readAllLines(input)) {
            if (!line.isBlank()) questions.add(mapper.readValue(line, TestSet.class));
        }
        Assertions.assertFalse(questions.isEmpty(), "题集为空：" + input);

        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        Path dir = Files.createDirectory(input.resolveSibling("NaiveRAG-" + timestamp));
        log.info("NaiveRAG 共 {} 题，输出目录 {}", questions.size(), dir.toAbsolutePath());
        var calls = new LongSummaryStatistics();
        var prompt = new LongSummaryStatistics();
        var completion = new LongSummaryStatistics();
        var total = new LongSummaryStatistics();
        var time = new LongSummaryStatistics();
        try (var writer = Files.newBufferedWriter(dir.resolve("NaiveRAG_QA.jsonl"))) {
            for (int i = 0; i < questions.size(); i++) {
                TestSet t = questions.get(i);
                String label = "NaiveRAG 第 " + (i + 1) + " 题";
                var record = new EvalRecord();
                record.setFileId(t.getFileId());
                record.setType(t.getType());
                record.setQuestion(t.getQuestion());
                record.setGoldAnswer(t.getAnswer());

                // 与 HKG-RAG 一致，仅统计生成模型的调用和 usage，耗时包括向量检索。
                TokenUsageTracker.start();
                try {
                    long start = System.nanoTime();
                    var result = service.naiveRAG(t.getQuestion());
                    record.setTotalTimeMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                    var usage = TokenUsageTracker.snapshot();
                    Assertions.assertNotNull(result, label + " 调用失败");
                    Assertions.assertFalse(str(result.getAnswer()).isBlank(), label + " 答案为空");
                    Assertions.assertTrue(usage.llmCalls() > 0 && usage.promptTokens() > 0
                                    && usage.completionTokens() > 0
                                    && usage.totalTokens() == usage.promptTokens() + usage.completionTokens(),
                            label + " 模型用量缺失或不一致：" + usage);
                    record.setPredAnswer(result.getAnswer());
                    record.setLlmCalls(usage.llmCalls());
                    record.setPromptTokens(usage.promptTokens());
                    record.setCompletionTokens(usage.completionTokens());
                    record.setTotalTokens(usage.totalTokens());
                } finally {
                    TokenUsageTracker.stop();
                }

                writer.write(mapper.writeValueAsString(record));
                writer.newLine();
                writer.flush();
                calls.accept(record.llmCalls);
                prompt.accept(record.promptTokens);
                completion.accept(record.completionTokens);
                total.accept(record.totalTokens);
                time.accept(record.totalTimeMs);
                log.info("NaiveRAG {}/{} 耗时={}ms LLM调用={} tokens={} (in {}/out {})",
                        i + 1, questions.size(), record.totalTimeMs, record.llmCalls,
                        record.totalTokens, record.promptTokens, record.completionTokens);
            }
        }
        var summary = Map.of("questions", questions.size(), "llmCalls", calls, "promptTokens", prompt,
                "completionTokens", completion, "totalTokens", total, "totalTimeMs", time);
        mapper.writerWithDefaultPrettyPrinter().writeValue(dir.resolve("NaiveRAG_usage.json").toFile(), summary);
        log.info("NaiveRAG 完成 {} 题，LLM调用={}（题均 {}），tokens={}（题均 {}，输入 {}，输出 {}），目录 {}",
                questions.size(), calls.getSum(), calls.getAverage(), total.getSum(), total.getAverage(),
                prompt.getSum(), completion.getSum(), dir.toAbsolutePath());
        return dir;
    }

    /**
     * HKG-RAG问答
     * 输入:待评估的QA.jsonl 输出:HKGRAG_QA.jsonl
     */
    @Test
    @Order(2)
    public void testSet() {
        String inputPath = "src/main/resources/data/datasets/UltraDomain/mix/Mix_QA.jsonl";
        String outputPath = "src/main/resources/data/datasets/BISTU-OfficeQA/HKGRAG_mix_QA.jsonl";
        try {
            List<TestSet> testSetList = TextUtils.readJsonlToList(inputPath, TestSet.class);
            List<EvalRecord> records = new ArrayList<>();
            log.info("待测试{}个问题", testSetList.size());
            for (int i = 0; i < testSetList.size(); i++) {
                TestSet t = testSetList.get(i);
                MultiAgent.MultiAgentResult result = multiAgent.testMultiAgentWithTrace(t.getQuestion());
                EvalRecord record = new EvalRecord();
                record.setFileId(t.getFileId());
                record.setType(t.getType());
                record.setQuestion(t.getQuestion());
                record.setPredAnswer(result.finalAnswer());
                record.setGoldAnswer(t.getAnswer());
                record.setInitialAnswer(result.initialAnswer());
                record.setRoundAnswers(result.roundAnswers());
                record.setRoundVerdicts(result.roundVerdicts());
                record.setRoundTimeMs(result.roundTimeMs());
                record.setTotalTimeMs(result.totalTimeMs());
                record.setLlmCalls(result.llmCalls());
                record.setPromptTokens(result.promptTokens());
                record.setCompletionTokens(result.completionTokens());
                record.setTotalTokens(result.totalTokens());
                records.add(record);
                log.info("处理进度：{}/{}  耗时={}ms  轮数={}  LLM调用={}  tokens={}(in {}/out {})  结论={}",
                        i + 1, testSetList.size(),
                        result.totalTimeMs(), result.roundAnswers().size(),
                        result.llmCalls(), result.totalTokens(), result.promptTokens(), result.completionTokens(),
                        result.roundVerdicts());
            }
            TextUtils.writeJsonl(outputPath, records);
        } catch (Exception e) {
            log.error("数据集测试失败: {}", e.getMessage(), e);
        }
    }

    @Test
    @Order(3)
    public void evaluation() {
        try {
            String inputPath = "src/main/resources/data/result/HKGRAG_QA.jsonl";
            String detailOutputPath = "src/main/resources/data/result/evaluation/HKGRAG_Detail.jsonl";
            String summaryOutputPath = "src/main/resources/data/result/evaluation/HKGRAG_Summary.txt";
            List<EvalRecord> evalRecords = TextUtils.readJsonlToList(inputPath, EvalRecord.class);
            EvalSummary summary = Evaluator.evaluate(evalRecords, detailOutputPath, summaryOutputPath);
            Assertions.assertNotNull(summary);
        } catch (Exception e) {
            log.error("评估异常: {}", e.getMessage(), e);
        }
    }

    @Test
    @Order(4)
    public void testAssessService() {
        String inputPath = "src/main/resources/data/result/LightRAG_QA.jsonl";
        String detailOutputPath = "src/main/resources/data/result/modelEvaluate/LightRAG_LLMAssess_detail-1.jsonl";
        String resultOutputPath = "src/main/resources/data/result/modelEvaluate/LightRAG_LLMAssess_result-1.jsonl";

        int corePoolSize = 5;
        int maximumPoolSize = 10;
        long keepAliveTime = 60L;
        BlockingQueue<Runnable> workQueue = new ArrayBlockingQueue<>(200);
        ThreadFactory threadFactory = Executors.defaultThreadFactory();
        RejectedExecutionHandler handler = new ThreadPoolExecutor.CallerRunsPolicy();

        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                corePoolSize, maximumPoolSize, keepAliveTime, TimeUnit.SECONDS,
                workQueue, threadFactory, handler);

        try {
            List<EvalRecord> records = TextUtils.readJsonlToList(inputPath, EvalRecord.class);
            log.info("待评估{}个问题", records.size());

            List<AssessService.AssessResult> assessResults = new CopyOnWriteArrayList<>();
            AtomicInteger progress = new AtomicInteger(0);
            CountDownLatch latch = new CountDownLatch(records.size());

            for (EvalRecord record : records) {
                executor.execute(() -> {
                    try {
                        AssessService.AssessResult result =
                                assessService.Assess(record.getQuestion(),
                                        record.getPredAnswer(), record.getGoldAnswer());
                        assessResults.add(result);
                        log.info("处理进度：{}/{}", progress.incrementAndGet(), records.size());
                    } catch (Exception e) {
                        log.error("单条评估失败", e);
                    } finally {
                        latch.countDown();
                    }
                });
            }

            latch.await();
            executor.shutdown();

            Map<String, Double> llmScore = EvaluationUtils.llmScore(assessResults);
            TextUtils.writeJsonl(detailOutputPath, assessResults);
            TextUtils.writeJsonl(resultOutputPath, List.of(llmScore));
            log.info("===== 全部评估完成，结果已写入文件 =====");

        } catch (Exception e) {
            log.error("数据集测试失败: {}", e.getMessage(), e);
        }
    }

    /** 四组全部校验后才发出首个评分请求，校验通过的记录直接用于评分。 */
    private static Map<String, List<EvalRecord>> mixAssessInputs(Path dir, String[] methods) throws IOException {
        var mapper = new ObjectMapper();
        var source = Files.readAllLines(dir.getParent().resolve("Mix_QA.jsonl"));
        Assertions.assertEquals(130, source.size(), "Mix_QA.jsonl 题数不符");
        var gold = new ArrayList<TestSet>();
        for (String line : source) {
            gold.add(toTestSet(mapper.readValue(line, new TypeReference<Map<String, Object>>() {})));
        }
        var inputs = new LinkedHashMap<String, List<EvalRecord>>();
        for (String method : methods) {
            var path = dir.resolve(method + "_QA.jsonl");
            var lines = Files.readAllLines(path);
            Assertions.assertEquals(gold.size(), lines.size(), path + " 题数不符");
            var records = new ArrayList<EvalRecord>();
            for (int i = 0; i < lines.size(); i++) {
                var actual = mapper.readValue(lines.get(i), EvalRecord.class);
                var expected = gold.get(i);
                String label = method + " 第 " + (i + 1) + " 题";
                Assertions.assertEquals(expected.getQuestion(), actual.question, label + " 题目或顺序不符");
                Assertions.assertEquals(expected.getFileId(), actual.fileId, label + " context_id 不符");
                Assertions.assertEquals(expected.getAnswer(), actual.goldAnswer, label + " 标准答案不符");
                Assertions.assertFalse(str(actual.predAnswer).isBlank(), label + " 缺少预测答案");
                records.add(actual);
            }
            inputs.put(method, records);
        }
        return inputs;
    }

    private static void writeMixAssessment(Path path, List<?> records) throws IOException {
        var mapper = new ObjectMapper();
        var temp = Files.createTempFile(path.getParent(), "assess-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) {
                for (var record : records) {
                    writer.write(mapper.writeValueAsString(record));
                    writer.newLine();
                }
            }
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Test
    @Order(5)
    public void runAllLLMAssess() {
        String inputDir="src/main/resources/data/datasets/BISTU-OfficeQA/";
        String resultDir = "src/main/resources/data/datasets/BISTU-OfficeQA/";
        String[] methods = {"HKGRAG_Initial"};
 //       String[] methods = {"HKGRAG_Flat", "HKGRAG_Hierarchical","HKGRAG_Fixed" ,"HKGRAG_Adaptive"};
//        String[] methods = {"NaiveRAG", "GraphRAG","LightRAG" ,"LeanRAG","HKGRAG"};
        int corePoolSize = 8;
        int maximumPoolSize = 20;
        long keepAliveTime = 80L;
        BlockingQueue<Runnable> workQueue = new ArrayBlockingQueue<>(200);
        ThreadFactory threadFactory = Executors.defaultThreadFactory();
        RejectedExecutionHandler handler = new ThreadPoolExecutor.CallerRunsPolicy();

        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                corePoolSize, maximumPoolSize, keepAliveTime, TimeUnit.SECONDS,
                workQueue, threadFactory, handler);

        // 方法名 -> LLM评分 (contentComprehensiveness, empowerment, diversity, overall)
        Map<String, Map<String, Double>> allLLMScores = new LinkedHashMap<>();

        try {
            for (String method : methods) {
                String qaPath = inputDir + method + "_QA.jsonl";
                String detailPath = resultDir + method + "_LLMAssess_detail-5.jsonl";
                String resultPath = resultDir + method + "_LLMAssess_result-5.jsonl";

                log.info("========== 开始 LLM 评估方法: {} ==========", method);

                List<EvalRecord> records = TextUtils.readJsonlToList(qaPath, EvalRecord.class);
                log.info("[{}] 待评估 {} 条记录", method, records.size());

                // 固定下标写入：每个并发任务只写自己的下标，输出顺序与 QA 顺序一致
                AssessService.AssessResult[] details = new AssessService.AssessResult[records.size()];
                AtomicInteger progress = new AtomicInteger(0);
                CountDownLatch latch = new CountDownLatch(records.size());

                for (int i = 0; i < records.size(); i++) {
                    final int index = i;
                    EvalRecord record = records.get(i);
                    executor.execute(() -> {
                        try {
                            AssessService.AssessResult result =
                                    assessService.Assess(record.getQuestion(),
                                            record.getPredAnswer(), record.getGoldAnswer());
                            details[index] = result;
                            log.info("[{}] 处理进度：{}/{}", method, progress.incrementAndGet(), records.size());
                        } catch (Exception e) {
                            log.error("[{}] 单条评估失败", method, e);
                        } finally {
                            latch.countDown();
                        }
                    });
                }

                latch.await();

                // 剔除失败条目，保持 QA 相对顺序
                List<AssessService.AssessResult> assessResults = new ArrayList<>();
                for (AssessService.AssessResult d : details) {
                    if (d != null) {
                        assessResults.add(d);
                    }
                }
                int failed = records.size() - assessResults.size();
                if (failed > 0) {
                    log.warn("[{}] 有 {} 条评估失败，已从输出中剔除", method, failed);
                }

                Map<String, Double> llmScore = EvaluationUtils.llmScore(assessResults);
                TextUtils.writeJsonl(detailPath, assessResults);
                TextUtils.writeJsonl(resultPath, List.of(llmScore));

                allLLMScores.put(method, llmScore);
                log.info("[{}] LLM 评估完成: comprehensiveness={:.2f}, empowerment={:.2f}, diversity={:.2f}, overall={:.2f}",
                        method,
                        llmScore.get("comprehensiveness"),
                        llmScore.get("empowerment"),
                        llmScore.get("diversity"),
                        llmScore.get("overall"));
            }

            executor.shutdown();

            // 生成 LLM 评分对比表格
            // writeLLMComparisonTable(allLLMScores, resultDir + "LLM_Comparison-1.txt");
            log.info("========== 全部 LLM 评估完成，对比表格已生成 ==========");

        } catch (Exception e) {
            log.error("LLM 批量评估失败: {}", e.getMessage(), e);
            executor.shutdownNow();
        }
    }
    /**
     * 从已有的 _QA.jsonl 文件重新计算指标（使用词级分词），生成新的对比表格
     */
    @Test
    public void revaluateFromQA() {
        String resultDir = "src/main/resources/data/datasets/UltraDomain/agriculture/";
        String[] methods = {"NaiveRAG", "GraphRAG", "LightRAG", "HKGRAG"};
        Map<String, Map<String, Double>> allScores = new LinkedHashMap<>();

        try {
            for (String method : methods) {
                String qaPath = resultDir + method + "_QA.jsonl";
                log.info("========== 重新评估方法: {} ==========", method);

                List<EvalRecord> records = TextUtils.readJsonlToList(qaPath, EvalRecord.class);
                log.info("[{}] 读取 {} 条记录", method, records.size());

                // 逐条计算指标并汇总
                double totalEM = 0, totalF1 = 0, totalRougeL = 0, totalRecall = 0;
                for (EvalRecord r : records) {
                    String pred = r.getPredAnswer();
                    String gold = r.getGoldAnswer();

                    totalEM += EvaluationUtils.exactMatch(pred, gold) ? 1.0 : 0.0;
                    totalF1 += EvaluationUtils.f1Score(pred, gold);
                    totalRougeL += EvaluationUtils.rougeL(pred, gold);
                    totalRecall += EvaluationUtils.recallScore(pred, gold);
                }

                int n = records.size();
                Map<String, Double> scores = new LinkedHashMap<>();
                scores.put("EM", totalEM / n);
                scores.put("F1", totalF1 / n);
                scores.put("RougeL", totalRougeL / n);
                scores.put("Recall", totalRecall / n);
                allScores.put(method, scores);

                log.info("[{}] 重新评估完成: EM={:.4f}, F1={:.4f}, RougeL={:.4f}, Recall={:.4f}",
                        method, scores.get("EM"), scores.get("F1"), scores.get("RougeL"), scores.get("Recall"));
            }

            // 写入新的对比表格
            EvaluationUtils.writeComparisonTable(allScores, resultDir + "agriculture_All_Methods_Comparison.txt");
            log.info("========== 全部重新评估完成，新表格已生成: agriculture_All_Methods_Comparison.txt ==========");

        } catch (Exception e) {
            log.error("重新评估失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 运行四种 NaiveRAG 与 HKG-RAG方法，自动评估，输出详细文件 + 汇总对比表格
     */
    @Test
    public void runAllMethods() {
        String inputPath = "src/main/resources/data/datasets/Bistu/Agri_QA.jsonl";
        String resultDir = "src/main/resources/data/datasets/Bistu";

        Map<String, Function<String, String>> methods = new LinkedHashMap<>();
        methods.put("NaiveRAG", q -> baseLineService.naiveRAG(q).getAnswer());
        methods.put("HKGRAG", multiAgent::testMultiAgent);

        try {
            List<TestSet> testSetList = TextUtils.readJsonlToList(inputPath, TestSet.class);
            log.info("测试集共 {} 条数据，将用 {} 种方法分别测试", testSetList.size(), methods.size());

            // 方法名 -> 整体指标（直接复用 Evaluator 返回的 EvalSummary）
            Map<String, Map<String, Double>> allMethodScores = new LinkedHashMap<>();

            for (Map.Entry<String, Function<String, String>> entry : methods.entrySet()) {
                String methodName = entry.getKey();
                Function<String, String> ragMethod = entry.getValue();

                log.info("========== 开始测试方法: {} ==========", methodName);

                // Step1: 生成答案
                List<EvalRecord> records = new ArrayList<>();
                for (int i = 0; i < testSetList.size(); i++) {
                    TestSet t = testSetList.get(i);
                    EvalRecord record = new EvalRecord();
//                    record.setFileId(t.getFileId());
//                    record.setType(t.getType());
                    record.setQuestion(t.getQuestion());
                    record.setPredAnswer(ragMethod.apply(t.getQuestion()));
                    record.setGoldAnswer(t.getAnswer());
                    records.add(record);
                    log.info("[{}] 处理进度：{}/{}", methodName, i + 1, testSetList.size());
                }

                // Step2: 写 Q&A 文件
                String qaPath = resultDir + methodName + "_QA.jsonl";
                TextUtils.writeJsonl(qaPath, records);
                log.info("[{}] Q&A 文件已写入: {}", methodName, qaPath);

                // Step3: 评估（Evaluator 内部一次遍历完成评估+汇总，返回 summary 复用）
                String detailPath = resultDir + methodName + "_Detail.jsonl";
                String summaryPath = resultDir + methodName + "_Summary.txt";
                EvalSummary summary = Evaluator.evaluate(records, detailPath, summaryPath);
                if (summary == null) {
                    log.error("[{}] 评估失败", methodName);
                    continue;
                }

                // 直接复用 summary.overall()，不再重复遍历计算
                allMethodScores.put(methodName, summary.overall());
                log.info("[{}] 测试+评估完成", methodName);
            }

            // Step4: 生成汇总对比表格
            EvaluationUtils.writeComparisonTable(allMethodScores, resultDir + "All_Methods_Comparison.txt");
            log.info("========== 全部方法测试完成，汇总表格已生成 ==========");

        } catch (Exception e) {
            log.error("批量测试失败: {}", e.getMessage(), e);
        }
    }

}
