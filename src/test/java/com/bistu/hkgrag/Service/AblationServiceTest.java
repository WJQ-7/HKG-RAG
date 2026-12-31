package com.bistu.hkgrag.Service;

import com.bistu.hkgrag.config.PromptConfig;
import com.bistu.hkgrag.dao.milvus.model.DoCluster;
import com.bistu.hkgrag.dao.milvus.model.DoEntity;
import com.bistu.hkgrag.dao.milvus.model.DoFile;
import com.bistu.hkgrag.dao.milvus.service.ClusterService;
import com.bistu.hkgrag.dao.milvus.service.EntityService;
import com.bistu.hkgrag.dao.milvus.service.FileService;
import com.bistu.hkgrag.dao.neo4j.service.Neo4jService;
import com.bistu.hkgrag.llm.agent.EvidenceStore;
import com.bistu.hkgrag.llm.agent.EvaluationAgent.EvaluationResult;
import com.bistu.hkgrag.llm.agent.RetrievalAgent.AnswerResult;
import com.bistu.hkgrag.llm.agent.RetrievalAgent.ToolCallTrace;
import com.bistu.hkgrag.llm.agent.RetrievalTools;
import com.bistu.hkgrag.llm.agent.QuestionAnalysisAgent.RetrievalPlanResponse;
import com.bistu.hkgrag.llm.model.agent.EvalRecord;
import com.bistu.hkgrag.llm.model.agent.TestSet;
import com.bistu.hkgrag.llm.service.FixedRetrievalService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.milvus.v2.client.MilvusClientV2;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.neo4j.core.Neo4jClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

import static com.bistu.hkgrag.llm.agent.QuestionAnalysisAgent.QueryType.*;
import static com.bistu.hkgrag.llm.service.FixedRetrievalService.GraphMode.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

public class AblationServiceTest {
    private static final Path MIX = Path.of("src/main/resources/data/datasets/UltraDomain/mix");
    private final ObjectMapper mapper = new ObjectMapper();

    // IDEA 单独执行测试方法时可能跳过类级条件，也可能新建未携带 VM 参数的临时配置。
    private static String datasetName(Properties options) {
        String dataset = options.getProperty("ablation.dataset", "bistu").strip();
        if (!dataset.equals("bistu") && !dataset.equals("mix")) {
            throw new IllegalArgumentException("ablation.dataset 只能为 bistu 或 mix");
        }
        return dataset;
    }

    @Test
    void datasetDefaultsToBistuWhenIdeaOmitsVmOptions() {
        var options = new Properties();
        assertEquals("bistu", datasetName(options));
        options.setProperty("ablation.dataset", "mix");
        assertEquals("mix", datasetName(options));
        options.setProperty("ablation.dataset", "other");
        assertThrows(IllegalArgumentException.class, () -> datasetName(options));
    }

    /**
     * 离线测试默认运行。真实实验加 -Dablation.dataset=bistu 或 mix，默认跑 1 题。
     * -Dablation.offset=0 从首题开始，-Dablation.limit=0 跑完剩余题。
     * BISTU 全量 200 题：-Dablation.dataset=bistu -Dablation.offset=0 -Dablation.limit=0
     * 启动前将 Milvus 三张表和 Neo4j 指向同一数据集的已构建索引。
     */
    @Nested
    @EnabledIfSystemProperty(named = "ablation.dataset", matches = "bistu|mix")
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
    class Dataset {
        @Autowired AutowireCapableBeanFactory factory;
        @Autowired MilvusClientV2 milvus;
        @Autowired Neo4jClient neo;
        @Autowired @Qualifier("qwenEmbeddingModel") EmbeddingModel embedding;
        @Autowired @Qualifier("qwen7bInsChatClient") ChatClient chat;
        @Value("${HKG-RAG.llm.qwen.base-url}") String url;
        @Value("${HKG-RAG.llm.qwen.api-key}") String key;
        @Value("${HKG-RAG.llm.qwen.model}") String model;

        @Test
        @DisabledIfSystemProperty(named = "ablation.adaptive", matches = "true")
        @DisabledIfSystemProperty(named = "ablation.matched", matches = "true")
        void compareFlatAndHierarchical() throws IOException {
            String dataset = datasetName(System.getProperties());
            if (dataset.equals("mix")) {
                runMix();
                return;
            }
            int offset = Integer.parseInt(System.getProperty("ablation.offset", "0"));
            int limit = Integer.parseInt(System.getProperty("ablation.limit", "1"));
            assertTrue(offset >= 0 && limit >= 0);
            Path input = Path.of("src/main/resources/data/datasets/BISTU-OfficeQA/rebuild_bistu.jsonl");
            System.out.printf("消融输入 %s，跳过 %d 题，运行 %s%n", input.toAbsolutePath(), offset,
                    limit == 0 ? "剩余全部题目" : limit + " 题");
            PromptConfig prompts = new PromptConfig();
            prompts.setLang("zh");
            var client = AblationModel.vllmClient(url, key);
            var llm = new AblationModel(client, model, prompts, mapper);
            var calls = new Calls();
            var retrieval = retrieval(calls, llm);
            Path outputRoot = Path.of("src/main/resources/data/datasets/Bistu/ablation");
            Path dir = outputRoot.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")));
            Files.createDirectories(dir.getParent());
            Files.createDirectory(dir);
            System.out.println("消融结果目录 " + dir.toAbsolutePath());
            try (var lines = Files.lines(input);
                 var flat = Files.newBufferedWriter(dir.resolve("HKGRAG_Flat_QA.jsonl"));
                 var hkg = Files.newBufferedWriter(dir.resolve("HKGRAG_Fixed_QA.jsonl"));
                 var trace = Files.newBufferedWriter(dir.resolve("pairs.jsonl"))) {
                var rows = lines.filter(s -> !s.isBlank()).skip(offset).limit(limit == 0 ? Long.MAX_VALUE : limit).iterator();
                assertTrue(rows.hasNext(), "没有选中测试问题");
                int index = offset;
                while (rows.hasNext()) {
                    var row = mapper.readTree(rows.next());
                    var pair = compare(row, ++index, model, llm, retrieval, calls);
                    var results = pair.runs();
                    // 两组全部成功后才落盘，避免将不完整的配对混入评分文件。
                    write(trace, pair);
                    write(flat, results.get("M0").qa());
                    write(hkg, results.get("M1").qa());
                    System.out.printf("%s #%d M0/M1 总 Token %d / %d%n", dataset, index,
                            results.get("M0").qa().totalTokens, results.get("M1").qa().totalTokens);
                }
            }
        }

        // -Dablation.dataset=bistu -Dablation.matched=true，首次 1 题，指定 limit=0 跑全量。
        @Test
        @DisabledIfSystemProperty(named = "ablation.adaptive", matches = "true")
        @EnabledIfSystemProperty(named = "ablation.matched", matches = "true")
        void rerunMatchedM1() throws Exception {
            if (datasetName(System.getProperties()).equals("mix")) {
                runMix();
                return;
            }
            assertEquals("bistu", datasetName(System.getProperties()));
            Path root = Path.of("src/main/resources/data/datasets/Bistu/ablation");
            Path dir = root.resolve("M1-Matched");
            Path cache = Files.createDirectories(dir.resolve("checkpoints"));
            var pairs = Files.readAllLines(root.resolve("pairs.jsonl"));
            var rows = Files.readAllLines(root.resolve("../../BISTU-OfficeQA/rebuild_bistu.jsonl"));
            assertEquals(200, pairs.size());
            assertEquals(rows.size(), pairs.size());
            int limit = Integer.parseInt(System.getProperty("ablation.limit", "1"));
            int count = limit == 0 ? pairs.size() : limit;
            assertTrue(count > 0 && count <= pairs.size());
            int workers = Integer.parseInt(System.getProperty("ablation.workers", "1"));
            assertTrue(workers >= 1 && workers <= 16);
            var llm = new AblationModel(AblationModel.vllmClient(url, key), model, new PromptConfig(), mapper);
            var pool = Executors.newFixedThreadPool(workers);
            List<Future<MatchedRow>> jobs = new ArrayList<>();
            try {
                for (int i = 0; i < count; i++) {
                    int index = i;
                    jobs.add(pool.submit(() -> {
                        Pair pair = mapper.readValue(pairs.get(index), Pair.class);
                        var row = mapper.readTree(rows.get(index));
                        assertEquals(index + 1, pair.questionId());
                        assertEquals(model, pair.model());
                        var m0 = pair.runs().get("M0");
                        var m1 = pair.runs().get("M1");
                        assertEquals(row.get("question").asText(), m0.qa().question);
                        assertEquals(m0.qa().question, m1.qa().question);
                        int budget = Math.min(AblationModel.EVIDENCE, Math.min(m0.evidenceTokens(), m1.evidenceTokens()));
                        String fingerprint = fingerprint(pairs.get(index));
                        Path checkpoint = cache.resolve("%03d.json".formatted(index + 1));
                        if (Files.exists(checkpoint)) {
                            var saved = mapper.readValue(Files.readString(checkpoint), MatchedRow.class);
                            assertEquals(fingerprint, saved.sourceHash(), "原始配对数据已改变");
                            assertEquals(budget, saved.budget());
                            assertEquals(index + 1, saved.questionId());
                            assertEquals(m0.qa().question, saved.run().qa().question);
                            assertFalse(saved.run().qa().predAnswer.isBlank());
                            assertTrue(saved.run().evidenceTokens() <= budget && saved.run().evidenceTokens() >= budget * 0.99);
                            return saved;
                        }
                        var calls = new Calls();
                        var service = retrieval(calls, llm);
                        long start = System.nanoTime();
                        var matched = service.retrieveMatched(m0.qa().question, pair.analysis().plan(),
                                m1.selectedEvidenceIds(), m1.evidenceTokens(), budget);
                        calls.check();
                        long retrievalMs = elapsed(start);
                        var evidence = matched.result();
                        var reply = llm.answer(m0.qa().question, evidence.text(), pair.analysis().usage());
                        var qa = record(row, reply.content(), pair.analysis().usage().plus(reply.usage()),
                                pair.analysisTimeMs() + elapsed(start));
                        var run = new Run(qa, evidence.toolHits().size(), evidence.tokens(), evidence.candidateCount(),
                                evidence.toolHits(), evidence.evidenceIds(), calls.embedding, calls.milvus, calls.neo, retrievalMs);
                        var result = new MatchedRow(index + 1, fingerprint, budget, matched.lastItemTruncated(),
                                matched.sameRanking(), evidence.toolHits().equals(m1.toolHits()), 1, reply.usage(), run);
                        Path temp = Files.createTempFile(cache, "pending-", ".tmp");
                        Files.writeString(temp, mapper.writeValueAsString(result));
                        Files.move(temp, checkpoint);
                        System.out.printf("Matched #%d evidence %d/%d total %d%n", index + 1, evidence.tokens(), budget, qa.totalTokens);
                        return result;
                    }));
                }
                List<MatchedRow> completed = new ArrayList<>();
                for (var job : jobs) completed.add(job.get());
                String prefix = count == pairs.size() ? "M1-Matched" : "preview-" + count;
                try (var answers = Files.newBufferedWriter(dir.resolve(prefix + "_QA.jsonl"));
                     var traces = Files.newBufferedWriter(dir.resolve(prefix + "_trace.jsonl"))) {
                    for (var item : completed) {
                        write(answers, item.run().qa());
                        write(traces, item);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        /**
         * 方案 B，复用原始 M1 的问题分析。默认仅 M2，加 -Dablation.reflect=true 继续生成 M3。
         * IDEA 选择 BISTU M2 配置，或 -Dablation.dataset=bistu -Dablation.adaptive=true -Dablation.limit=0。
         */
        @Test
        @EnabledIfSystemProperty(named = "ablation.adaptive", matches = "true")
        void runAdaptiveRetrieval() throws IOException {
            if (datasetName(System.getProperties()).equals("mix")) {
                runMix();
                return;
            }
            assertEquals("bistu", datasetName(System.getProperties()));
            Path root = Path.of("src/main/resources/data/datasets/Bistu/ablation");
            var pairs = Files.readAllLines(root.resolve("pairs.jsonl"));
            var rows = Files.readAllLines(root.resolve("../../BISTU-OfficeQA/rebuild_bistu.jsonl"));
            assertEquals(200, rows.size());
            assertEquals(rows.size(), pairs.size());
            int offset = Integer.parseInt(System.getProperty("ablation.offset", "0"));
            int limit = Integer.parseInt(System.getProperty("ablation.limit", "1"));
            assertTrue(offset >= 0 && offset < rows.size() && limit >= 0, "无效的 offset 或 limit");
            int end = limit == 0 ? rows.size() : offset + Math.min(limit, rows.size() - offset);
            boolean reflect = Boolean.getBoolean("ablation.reflect");
            boolean rerank = Boolean.getBoolean("ablation.rerank");
            String m2Name = rerank ? "M2-Rerank" : "M2";
            String m3Name = rerank ? "M3-Rerank" : "M3";
            var prompts = new PromptConfig();
            var llm = new AblationModel(AblationModel.vllmClient(url, key), model, prompts, mapper);
            var calls = new Calls();
            var create = adaptiveFactory(calls, prompts, llm, rerank);
            Path experiment = root.resolve(rerank ? "adaptive-rerank" : "adaptive");
            Path cache = Files.createDirectories(experiment.resolve("checkpoints"));
            System.out.printf("BISTU %s 第 %d 至 %d 题，断点目录 %s%n",
                    reflect ? m2Name + " + " + m3Name : m2Name, offset + 1, end, cache.toAbsolutePath());
            List<AdaptiveTrace> initial = new ArrayList<>(), finalRuns = new ArrayList<>();
            for (int i = offset; i < end; i++) {
                var row = mapper.readTree(rows.get(i));
                var pair = mapper.readValue(pairs.get(i), Pair.class);
                validateSource(row, pair, i + 1, model);
                var hash = fingerprint((rerank ? "adaptive-rerank-v1\n" : "adaptive-v1\n")
                        + pairs.get(i) + "\n" + rows.get(i));
                var saved = adaptiveQuestion(row, pair, hash, cache, calls, create, reflect);
                initial.add(saved.m2());
                if (reflect) finalRuns.add(saved.m3());
                var qa = saved.m2().qa();
                System.out.printf("#%d M1/%s Token %d/%d，LLM %d 次，工具 %d 次，证据 %d Token%s%n",
                        i + 1, m2Name, pair.runs().get("M1").qa().totalTokens, qa.totalTokens, qa.llmCalls,
                        saved.m2().toolCalls(), saved.m2().rounds().get(0).evidenceTokens(),
                        reflect ? "，M3 共 " + saved.m3().rounds().size() + " 轮" : "");
            }
            // 只有完整 200 题才发布到评估目录，预览和分段运行不会覆盖正式文件。
            Path output = initial.size() == rows.size() ? root
                    : Files.createDirectories(experiment.resolve("preview-" + (offset + 1) + "-" + end));
            exportAdaptive(output, m2Name, initial);
            if (reflect) exportAdaptive(output, m3Name, finalRuns);
        }


        private Function<EvidenceStore, AdaptiveAblation> adaptiveFactory(
                Calls calls, PromptConfig prompts, AblationModel llm, boolean rerank) {
            var clients = clients(calls, true);
            var ranker = rerank ? new FixedRetrievalService(clients.entities(), clients.graph(), clients.files(),
                    clients.clusters(), clients.vectors(), llm::tokens) : null;
            return store -> {
                var tools = new RetrievalTools(clients.graph(), clients.clusters(), clients.entities(), clients.files(), store);
                factory.autowireBean(tools);
                return new AdaptiveAblation(chat, tools, store, prompts, llm::tokens, ranker);
            };
        }

        // 只读抽查，防止切换题集后仍连着 BISTU。预检请求不纳入实验成本。
        private void checkMixIndexes(JsonNode sample) {
            var c = clients(new Calls(), false);
            var id = sample.get("context_id").asText();
            assertFalse(c.graph().findNodeByEntitiesIdAndLabel(List.of(id), "文档").isEmpty(),
                    "Neo4j 未命中 Mix 文档，请确认已切换到 Mix 图谱。");
            assertTrue(c.files().isFileIdExist(sample.get("chunk_ids").get(0).asText()),
                    "Milvus file 未命中 Mix 分块，请确认文档集合。");
            for (String label : List.of("内容实体", "主题聚类节点")) {
                var ids = neo.query("MATCH (n:`" + label + "`) RETURN n.entityId AS id LIMIT 3")
                        .fetch().all().stream().map(m -> (String) m.get("id")).toList();
                assertFalse(ids.isEmpty(), "Mix 图谱缺少" + label);
                for (String key : ids) {
                    assertTrue(label.equals("内容实体") ? c.entities().isEntityIdExist(key)
                                    : c.clusters().isClusterIdExist(key),
                            "Mix " + label + "在 Neo4j 和 Milvus 间 ID 不一致，请检查集合和索引版本。");
                }
            }
            System.out.println("Mix 文档、实体、主题索引抽查通过。");
        }

        /** Mix 首题试跑全部四组，正式实验分固定组和自适应组，共享逐题断点。 */
        private void runMix() throws IOException {
            var rows = Files.readAllLines(MIX.resolve("Mix_QA.jsonl")).stream().filter(s -> !s.isBlank()).toList();
            assertEquals(130, rows.size(), "Mix 题集大小发生变化");
            int offset = Integer.parseInt(System.getProperty("ablation.offset", "0"));
            int limit = Integer.parseInt(System.getProperty("ablation.limit", "1"));
            assertTrue(offset >= 0 && offset < rows.size() && limit >= 0);
            int end = limit == 0 ? rows.size() : offset + Math.min(limit, rows.size() - offset);
            boolean adaptiveOnly = Boolean.getBoolean("ablation.adaptive");
            boolean adaptive = adaptiveOnly || Boolean.getBoolean("ablation.mixPreview");
            assertFalse(Boolean.getBoolean("ablation.reflect"), "Mix 本次只比较初始答案");
            if (adaptive) assertTrue(Boolean.getBoolean("ablation.rerank"), "Mix M2 需开启 -Dablation.rerank=true");
            checkMixIndexes(mapper.readTree(rows.get(0)));
            Path root = MIX.resolve("ablation");
            Path cache = Files.createDirectories(root.resolve("checkpoints"));
            Path output = offset == 0 && end == rows.size() ? root
                    : Files.createDirectories(root.resolve("preview-" + (offset + 1) + "-" + end));
            var prompts = new PromptConfig();
            prompts.setLang("en");
            var llm = new AblationModel(AblationModel.vllmClient(url, key), model, prompts, mapper);
            var calls = new Calls();
            var fixed = retrieval(calls, llm);
            var create = adaptiveFactory(calls, prompts, llm, true);
            var pairs = new ArrayList<Pair>();
            var matched = new ArrayList<MixMatched>();
            var ranked = new ArrayList<AdaptiveTrace>();
            System.out.printf("Mix 第 %d 至 %d 题，结果目录 %s%n", offset + 1, end, output.toAbsolutePath());
            for (int i = offset; i < end; i++) {
                int id = i + 1;
                var row = mapper.readTree(rows.get(i));
                Path first = cache.resolve("fixed-%03d.json".formatted(id));
                Path second = cache.resolve("matched-%03d.json".formatted(id));
                FixedSnapshot saved;
                if (Files.exists(first)) {
                    saved = mapper.readValue(Files.readString(first), FixedSnapshot.class);
                } else {
                    assertFalse(adaptiveOnly, "缺少第 " + id + " 题固定组断点，请先运行 MIX 2");
                    saved = compareWithEvidence(row, id, model, llm, fixed, calls);
                    checkpoint(first, saved);
                }
                var pair = saved.pair();
                validateSource(row, pair, id, model);
                var hash = fingerprint("mix-v1\n" + rows.get(i) + "\n" + Files.readString(first));
                pairs.add(pair);
                if (!adaptiveOnly) {
                    var match = mixMatched(row, saved, hash, second, llm);
                    matched.add(match);
                    System.out.printf("Mix #%d 证据 Token M0=%d M1-Matched=%d M1=%d%n", id,
                            pair.runs().get("M0").evidenceTokens(), match.evidenceTokens(),
                            pair.runs().get("M1").evidenceTokens());
                }
                if (adaptive) {
                    var trace = adaptiveQuestion(row, pair, hash, cache, calls, create, false).m2();
                    assertNotNull(trace.rounds().get(0).rankedEvidence());
                    ranked.add(trace);
                    System.out.printf("Mix #%d M2-Rerank LLM=%d 工具=%d 总Token=%d%n", id,
                            trace.qa().llmCalls, trace.toolCalls(), trace.qa().totalTokens);
                }
            }
            if (!adaptiveOnly) {
                exportRows(output, "pairs", pairs);
                for (var name : List.of("M0", "M1")) {
                    exportRows(output, name + "_QA", pairs.stream().map(p -> p.runs().get(name).qa()).toList());
                }
                exportRows(output, "M1-Matched_trace", matched);
                exportRows(output, "M1-Matched_QA", matched.stream().map(MixMatched::qa).toList());
            }
            if (adaptive) exportAdaptive(output, "M2-Rerank", ranked);
        }


        private FixedRetrievalService retrieval(Calls calls, AblationModel llm) {
            var c = clients(calls, false);
            return new FixedRetrievalService(c.entities(), c.graph(), c.files(), c.clusters(), c.vectors(), llm::tokens);
        }

        private record Clients(EntityService entities, FileService files, ClusterService clusters,
                               Neo4jService graph, EmbeddingModel vectors) {}

        private Clients clients(Calls calls, boolean adaptive) {
            // 只代理本实验的客户端，不修改全局 Spring Bean。沿用项目的集合名和检索权重。
            var db = calls.counted(MilvusClientV2.class, milvus);
            var vectors = calls.counted(EmbeddingModel.class, embedding);
            var entities = new EntityService(db, vectors);
            var files = new FileService(db, vectors);
            var clusters = new ClusterService(db, vectors);
            for (var service : List.of(entities, files, clusters)) factory.autowireBean(service);
            var client = calls.counted(Neo4jClient.class, neo);
            var graph = adaptive ? new Neo4jService(client) {
                @Override
                public List<Map<String, String>> findFileByEntitiesId(List<String> ids) {
                    // 现有主题工具读取 id，而 BISTU 节点使用 fileId/entityId。仅在本实验做字段映射。
                    return super.findFileByEntitiesId(ids).stream().map(AblationServiceTest::topicDocument).toList();
                }
            } : new Neo4jService(client);
            return new Clients(entities, files, clusters, graph, vectors);
        }
    }

    // Mix 直接保存本次 M1 的原始输入，避免二次召回的 Top-K 漂移和短 ID 转 UUID。
    private record MixMatched(int questionId, String sourceHash, int budget, int evidenceTokens,
                              String evidenceText, int toolCalls, int embeddingCalls, int milvusCalls,
                              int neo4jCalls, EvalRecord qa) {}

    private MixMatched mixMatched(JsonNode row, FixedSnapshot saved, String hash, Path checkpoint,
                                  AblationModel llm) throws IOException {
        var pair = saved.pair();
        var m1 = pair.runs().get("M1");
        int budget = Math.min(pair.runs().get("M0").evidenceTokens(), m1.evidenceTokens());
        if (Files.exists(checkpoint)) {
            var match = mapper.readValue(Files.readString(checkpoint), MixMatched.class);
            assertEquals(hash, match.sourceHash(), "Mix 配对数据或配置发生变化");
            assertEquals(pair.questionId(), match.questionId());
            assertEquals(budget, match.budget());
            assertEquals(m1.qa().question, match.qa().question);
            assertTrue(match.evidenceTokens() <= budget && saved.hierarchicalText().startsWith(match.evidenceText()));
            return match;
        }
        long start = System.nanoTime();
        var evidence = AdaptiveAblation.fit(saved.hierarchicalText(), llm::tokens, budget);
        assertTrue(evidence.tokens() <= budget && budget - evidence.tokens() <= Math.max(1, budget * 0.01),
                "Mix 匹配证据与目标预算相差超过 1% 或一个 Token");
        var reply = llm.answer(m1.qa().question, evidence.text(), pair.analysis().usage());
        // 按独立实验组统计分析及检索成本；本次匹配只新增一次回答生成。
        var qa = record(row, reply.content(), pair.analysis().usage().plus(reply.usage()),
                pair.analysisTimeMs() + m1.retrievalTimeMs() + elapsed(start));
        var match = new MixMatched(pair.questionId(), hash, budget, evidence.tokens(), evidence.text(),
                m1.toolCalls(), m1.embeddingCalls(), m1.milvusCalls(), m1.neo4jCalls(), qa);
        checkpoint(checkpoint, match);
        return match;
    }

    private void exportRows(Path output, String name, List<?> rows) throws IOException {
        Path temp = Files.createTempFile(output, name, ".tmp");
        try (var out = Files.newBufferedWriter(temp)) {
            for (var item : rows) write(out, item);
        }
        Files.move(temp, output.resolve(name + ".jsonl"), StandardCopyOption.REPLACE_EXISTING);
    }

    private static Map<String, String> topicDocument(Map<String, String> node) {
        var doc = new HashMap<>(node);
        for (var field : List.of("fileId", "entityId", "id")) {
            if (node.get(field) != null && !node.get(field).isBlank()) {
                doc.put("id", node.get(field));
                return doc;
            }
        }
        throw new IllegalStateException("主题关联的文档节点缺少 ID");
    }

    private static String fingerprint(String source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(source.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void validateSource(JsonNode row, Pair pair, int index, String model) {
        assertEquals(index, pair.questionId());
        assertEquals(model, pair.model(), "模型与 M1 不一致");
        var qa = pair.runs().get("M1").qa();
        assertEquals(row.get("question").asText(), qa.question);
        var source = record(row, "", pair.analysis().usage(), 0);
        assertEquals(source.fileId, qa.fileId);
        assertEquals(source.type, qa.type);
        assertEquals(source.goldAnswer, qa.goldAnswer);
        assertNotNull(pair.analysis().plan().queryType());
        assertTrue(pair.analysis().usage().promptTokens() > 0 && pair.analysis().usage().completionTokens() > 0);
    }

    // qa 为可独立比较的累计成本。additional* 扣除缓存的首轮分析，M3 包含其复用的 M2。
    private record AdaptiveTrace(int questionId, String model, String sourceHash, EvalRecord qa,
                                 List<AdaptiveAblation.Round> rounds, List<AdaptiveAblation.Review> reviews,
                                 int toolCalls, int embeddingCalls, int milvusCalls, int neo4jCalls,
                                 int additionalLlmCalls, AblationModel.Usage additionalUsage) {}

    // Utils.buildEvidence 只读最后一次工具的完整结果。保留它，允许日后从首轮断点直接继续反思。
    private record InitialCheckpoint(AdaptiveTrace trace, String lastEvidence) {}
    private record AdaptivePair(AdaptiveTrace m2, AdaptiveTrace m3) {}

    private AdaptivePair adaptiveQuestion(JsonNode row, Pair pair, String hash, Path cache, Calls calls,
                                          Function<EvidenceStore, AdaptiveAblation> create, boolean reflect) throws IOException {
        int id = pair.questionId();
        String question = row.get("question").asText();
        Path first = cache.resolve("M2-%03d.json".formatted(id));
        Path last = cache.resolve("M3-%03d.json".formatted(id));
        calls.reset();
        var store = new EvidenceStore();
        var agent = create.apply(store);
        AdaptiveTrace m2;
        if (Files.exists(first)) {
            var saved = mapper.readValue(Files.readString(first), InitialCheckpoint.class);
            m2 = saved.trace();
            verifyTrace(m2, pair, hash, false);
            var key = lastEvidenceId(m2);
            if (!key.isEmpty()) store.store.put(key, Objects.requireNonNull(saved.lastEvidence()));
            calls.embedding = m2.embeddingCalls();
            calls.milvus = m2.milvusCalls();
            calls.neo = m2.neo4jCalls();
            System.out.printf("#%d 复用 M2 断点%n", id);
        } else {
            var round = agent.generate(question, pair.analysis(), pair.analysisTimeMs());
            calls.check();
            m2 = adaptiveTrace(row, pair, hash, List.of(round), List.of(), calls);
            verifyTrace(m2, pair, hash, false);
            checkpoint(first, new InitialCheckpoint(m2, store.get(lastEvidenceId(m2))));
        }
        if (!reflect) return new AdaptivePair(m2, null);
        AdaptiveTrace m3;
        if (Files.exists(last)) {
            m3 = mapper.readValue(Files.readString(last), AdaptiveTrace.class);
            verifyTrace(m3, pair, hash, true);
            assertEquals(m2.rounds().get(0), m3.rounds().get(0), "M3 与当前 M2 首轮不一致");
        } else {
            var rounds = new ArrayList<>(m2.rounds());
            var reviews = agent.reflect(question, rounds);
            calls.check();
            m3 = adaptiveTrace(row, pair, hash, rounds, reviews, calls);
            verifyTrace(m3, pair, hash, true);
            checkpoint(last, m3);
        }
        return new AdaptivePair(m2, m3);
    }

    private static String lastEvidenceId(AdaptiveTrace m2) {
        var tools = m2.rounds().get(0).answer().toolCalls();
        return tools.isEmpty() ? "" : tools.get(tools.size() - 1).evidenceId();
    }

    private static AdaptiveTrace adaptiveTrace(JsonNode row, Pair pair, String hash, List<AdaptiveAblation.Round> rounds,
                                               List<AdaptiveAblation.Review> reviews, Calls calls) {
        var usage = new AblationModel.Usage(0, 0);
        int llmCalls = 0, tools = 0;
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < rounds.size(); i++) {
            var round = rounds.get(i);
            usage = usage.plus(round.usage());
            llmCalls += 2 + round.decisions().size(); // 本轮分析和答案各一次，另加每次决策
            tools += round.answer().toolCalls().size();
            long time = round.timeMs();
            if (!reviews.isEmpty()) {
                var review = reviews.get(i);
                llmCalls++;
                usage = usage.plus(review.usage());
                time += review.timeMs();
            }
            times.add(time);
        }
        var answers = rounds.stream().map(r -> r.answer().finalAnswer()).toList();
        var qa = record(row, answers.get(answers.size() - 1), usage, times.stream().mapToLong(Long::longValue).sum());
        qa.llmCalls = llmCalls;
        qa.initialAnswer = answers.get(0);
        qa.roundAnswers = answers;
        qa.roundTimeMs = times;
        if (!reviews.isEmpty()) qa.roundVerdicts = reviews.stream().map(r -> r.result().success().name()).toList();
        var cached = pair.analysis().usage();
        var additional = new AblationModel.Usage(usage.promptTokens() - cached.promptTokens(),
                usage.completionTokens() - cached.completionTokens());
        return new AdaptiveTrace(pair.questionId(), pair.model(), hash, qa, rounds, reviews, tools,
                calls.embedding, calls.milvus, calls.neo, llmCalls - 1, additional);
    }

    private static void verifyTrace(AdaptiveTrace trace, Pair pair, String hash, boolean reflected) {
        assertEquals(hash, trace.sourceHash(), "数据源或配置与断点不一致");
        assertEquals(pair.questionId(), trace.questionId());
        assertEquals(pair.model(), trace.model());
        var qa = trace.qa();
        assertEquals(pair.runs().get("M1").qa().question, qa.question);
        assertEquals(pair.analysis().plan(), trace.rounds().get(0).plan());
        assertEquals(pair.analysis().usage(), trace.rounds().get(0).analysisUsage());
        assertEquals(trace.rounds().get(0).answer().finalAnswer(), qa.initialAnswer);
        assertEquals(trace.rounds().get(trace.rounds().size() - 1).answer().finalAnswer(), qa.predAnswer);
        assertFalse(qa.predAnswer.isBlank());
        assertEquals(reflected ? trace.rounds().size() : 0, trace.reviews().size());
        assertTrue(trace.rounds().size() <= (reflected ? AdaptiveAblation.MAX_ROUNDS : 1));
        assertEquals(trace.additionalLlmCalls() + 1L, qa.llmCalls);
        assertEquals(trace.additionalUsage().total() + pair.analysis().usage().total(), qa.totalTokens);
        for (var round : trace.rounds()) {
            assertTrue(round.evidenceTokens() <= AblationModel.EVIDENCE);
            assertTrue(round.answerUsage().completionTokens() <= AblationModel.ANSWER);
            assertTrue(round.decisions().size() <= AdaptiveAblation.MAX_DECISIONS);
            assertTrue(round.answer().toolCalls().size() <= AdaptiveAblation.MAX_TOOLS);
            assertEquals(round.answer().toolCalls().size(),
                    round.decisions().stream().mapToInt(AdaptiveAblation.Decision::executedTools).sum());
        }
    }

    private void checkpoint(Path file, Object value) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), "pending-", ".tmp");
        Files.writeString(temp, mapper.writeValueAsString(value));
        Files.move(temp, file);
    }

    private void exportAdaptive(Path output, String name, List<AdaptiveTrace> records) throws IOException {
        Path qa = Files.createTempFile(output, name, ".tmp");
        Path trace = Files.createTempFile(output, name, ".tmp");
        try (var answers = Files.newBufferedWriter(qa); var details = Files.newBufferedWriter(trace)) {
            for (var item : records) {
                write(answers, item.qa());
                write(details, item);
            }
        }
        Files.move(trace, output.resolve(name + "_trace.jsonl"), StandardCopyOption.REPLACE_EXISTING);
        Path result = output.resolve(name + "_QA.jsonl");
        Files.move(qa, result, StandardCopyOption.REPLACE_EXISTING);
        System.out.printf("%s 已保存 %d 题，平均 Token %.2f，LLM %.2f 次，工具 %.2f 次，文件 %s%n", name,
                records.size(), records.stream().mapToLong(r -> r.qa().totalTokens).average().orElseThrow(),
                records.stream().mapToLong(r -> r.qa().llmCalls).average().orElseThrow(),
                records.stream().mapToInt(AdaptiveTrace::toolCalls).average().orElseThrow(), result.toAbsolutePath());
    }

    private record MatchedRow(int questionId, String sourceHash, int budget, boolean lastItemTruncated,
                              boolean sameRanking, boolean sameToolHits, int newLlmCalls,
                              AblationModel.Usage newUsage, Run run) {}

    private record Pair(int questionId, String model, AblationModel.Analysis analysis,
                        long analysisTimeMs, int physicalLlmCalls, long physicalTotalTokens,
                        Map<String, Run> runs) {}

    private Pair compare(JsonNode row, int index, String model, AblationModel llm,
                         FixedRetrievalService retrieval, Calls calls) throws IOException {
        return compareWithEvidence(row, index, model, llm, retrieval, calls).pair();
    }

    private record FixedSnapshot(Pair pair, String hierarchicalText) {}

    private FixedSnapshot compareWithEvidence(JsonNode row, int index, String model, AblationModel llm,
                                              FixedRetrievalService retrieval, Calls calls) throws IOException {
        String hierarchicalText = "";
        String question = row.path("question").asText();
        assertFalse(question.isBlank());
        long start = System.nanoTime();
        var analysis = llm.analyze(question);
        long planMs = elapsed(start);
        // 交替执行顺序，降低首次调用和缓存对延迟比较的影响。
        var modes = index % 2 == 1 ? List.of(FLAT, HIERARCHICAL) : List.of(HIERARCHICAL, FLAT);
        Map<String, Run> results = new LinkedHashMap<>();
        for (var mode : modes) {
            calls.reset();
            start = System.nanoTime();
            var evidence = retrieval.retrieve(question, analysis.plan(), mode, AblationModel.EVIDENCE);
            if (mode == HIERARCHICAL) hierarchicalText = evidence.text();
            calls.check();
            long retrievalMs = elapsed(start);
            assertTrue(evidence.tokens() <= AblationModel.EVIDENCE);
            assertEquals(mode == FLAT ? 2 : 4, evidence.toolHits().size());
            var reply = llm.answer(question, evidence.text(), analysis.usage());
            var usage = analysis.usage().plus(reply.usage());
            var qa = record(row, reply.content(), usage, planMs + elapsed(start));
            results.put(mode == FLAT ? "M0" : "M1", new Run(qa, evidence.toolHits().size(),
                    evidence.tokens(), evidence.candidateCount(), evidence.toolHits(), evidence.evidenceIds(),
                    calls.embedding, calls.milvus, calls.neo, retrievalMs));
        }
        long physical = results.values().stream().mapToLong(run -> run.qa().totalTokens).sum()
                - analysis.usage().total();
        return new FixedSnapshot(new Pair(index, model, analysis, planMs, 1 + results.size(), physical, results),
                hierarchicalText);
    }

    private record Run(EvalRecord qa, int toolCalls, int evidenceTokens, int candidateCount,
                       Map<String, List<String>> toolHits, List<String> selectedEvidenceIds,
                       int embeddingCalls, int milvusCalls, int neo4jCalls, long retrievalTimeMs) {}

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static EvalRecord record(JsonNode row, String answer, AblationModel.Usage usage, long timeMs) {
        var qa = new EvalRecord();
        qa.fileId = row.path("fileId").asText(row.path("context_id").asText(""));
        if (row.hasNonNull("type")) qa.type = TestSet.Type.valueOf(row.get("type").asText());
        qa.question = row.get("question").asText();
        JsonNode gold = row.path("answer");
        if (gold.isArray()) {
            var answers = new StringJoiner("; ");
            gold.forEach(item -> answers.add(item.asText()));
            qa.goldAnswer = answers.toString();
        } else {
            qa.goldAnswer = gold.asText();
        }
        qa.predAnswer = answer;
        qa.initialAnswer = answer;
        qa.roundAnswers = List.of(answer);
        qa.totalTimeMs = timeMs;
        qa.llmCalls = 2; // 一次共享分析 + 本组一次生成
        qa.promptTokens = usage.promptTokens();
        qa.completionTokens = usage.completionTokens();
        qa.totalTokens = usage.total();
        return qa;
    }

    private void write(BufferedWriter out, Object record) throws IOException {
        out.write(mapper.writeValueAsString(record));
        out.newLine();
        out.flush();
    }

    /** 统计客户端 API 调用，不把批量 embedding 的每个向量重复计为一次请求。 */
    private static final class Calls {
        int embedding, milvus, neo;
        Throwable failure;

        void reset() {
            embedding = milvus = neo = 0;
            failure = null;
        }

        void check() {
            // 部分 DAO 记录异常后返回空集合，实验不能将客户端故障当成空召回。
            if (failure != null) throw new IllegalStateException("检索请求失败", failure);
        }

        <T> T counted(Class<T> type, T target) {
            ProxyFactory proxy = new ProxyFactory();
            proxy.setTarget(target);
            if (type.isInterface()) proxy.setInterfaces(type);
            else proxy.setProxyTargetClass(true);
            proxy.addAdvice((MethodInterceptor) invocation -> {
                String name = invocation.getMethod().getName();
                if (type == EmbeddingModel.class && name.equals("embed")) embedding++;
                if (type == Neo4jClient.class && name.equals("query")) neo++;
                if (type == MilvusClientV2.class && Set.of("search", "hybridSearch", "query").contains(name)) milvus++;
                try {
                    return invocation.proceed();
                } catch (Throwable error) {
                    failure = error;
                    throw error;
                }
            });
            return type.cast(proxy.getProxy());
        }
    }

    @Test
    void adaptiveCheckpointResumesBeforeReviewAndSeparatesUsage(@TempDir Path dir)
            throws IOException {
        var row = mapper.readTree("""
                {"question":"q","fileId":"f","type":"SINGLE_HOP","answer":"gold"}
                """);
        var plan = new RetrievalPlanResponse(SPECIFIC_DETAIL, List.of("a"), List.of());
        var analysis = new AblationModel.Analysis(plan, new AblationModel.Usage(100, 10));
        var baseline = new Run(record(row, "M1", new AblationModel.Usage(200, 30), 10),
                4, 20, 5, Map.of(), List.of(), 1, 2, 3, 4);
        var pair = new Pair(1, "qwen", analysis, 5, 3, 300, Map.of("M1", baseline));
        validateSource(row, pair, 1, "qwen");
        var answer = new AnswerResult("q", "first",
                List.of(new ToolCallTrace("searchFileByQuery", "{}", "key", "摘要")));
        var first = new AdaptiveAblation.Round(plan, analysis.usage(), 5,
                List.of(new AdaptiveAblation.Decision(new AblationModel.Usage(200, 20), 1, 1, List.of()),
                        new AdaptiveAblation.Decision(new AblationModel.Usage(300, 3), 0, 0, List.of())),
                "model_stop", 25, false, answer, new AblationModel.Usage(400, 40), 10, 15, null);
        var agent = mock(AdaptiveAblation.class);
        var calls = new Calls();
        List<EvidenceStore> stores = new ArrayList<>();
        Function<EvidenceStore, AdaptiveAblation> create = store -> {
            stores.add(store);
            return agent;
        };
        when(agent.generate("q", analysis, 5)).thenAnswer(invocation -> {
            calls.neo++;
            stores.get(0).store.put("key", "证据");
            return first;
        });
        when(agent.reflect(eq("q"), anyList())).thenAnswer(invocation -> {
            assertEquals("证据", stores.get(1).get("key"));
            var pass = new EvaluationResult(EvaluationResult.Evaluation.PASS, "通过", null);
            return List.of(new AdaptiveAblation.Review(pass, new AblationModel.Usage(500, 50), 7));
        });
        var initial = adaptiveQuestion(row, pair, "source", dir, calls, create, false);
        assertNull(initial.m3());
        verify(agent, never()).reflect(anyString(), anyList());
        assertEquals(1073, initial.m2().qa().totalTokens);
        assertEquals(4, initial.m2().qa().llmCalls);
        assertEquals(963, initial.m2().additionalUsage().total());
        assertEquals(3, initial.m2().additionalLlmCalls());
        var both = adaptiveQuestion(row, pair, "source", dir, calls, create, true);
        var resumed = adaptiveQuestion(row, pair, "source", dir, calls, create, true);
        verify(agent).generate("q", analysis, 5);
        verify(agent).reflect(eq("q"), anyList());
        assertEquals(1, resumed.m3().neo4jCalls());
        assertEquals(1623, resumed.m3().qa().totalTokens);
        assertEquals(5, resumed.m3().qa().llmCalls);
        assertEquals(22, resumed.m3().qa().totalTimeMs);
        assertEquals(List.of("PASS"), resumed.m3().qa().roundVerdicts);
        assertEquals(both.m2().qa().predAnswer, resumed.m3().qa().initialAnswer);
        assertThrows(AssertionError.class, () -> adaptiveQuestion(row, pair, "other", dir, calls, create, false));
        exportAdaptive(dir, "M2", List.of(resumed.m2()));
        var qa = mapper.readValue(Files.readString(dir.resolve("M2_QA.jsonl")), EvalRecord.class);
        assertEquals("first", qa.predAnswer);
        assertNull(qa.roundVerdicts);
        assertEquals(1073, qa.totalTokens);
    }

    @Test
    void adaptiveTopicUsesTheSameDocumentIdPriorityAsFixedRetrieval() {
        var doc = Map.of("entityId", "node", "fileId", "file", "id", "other");
        assertEquals("file", topicDocument(doc).get("id"));
        assertEquals("node", topicDocument(Map.of("entityId", "node")).get("id"));
        assertEquals("other", doc.get("id"));
        assertThrows(IllegalStateException.class, () -> topicDocument(Map.of()));
    }

    @Test
    void mixMatchesSavedEvidenceWithoutAnotherRetrieval(@TempDir Path dir) throws IOException {
        var row = mapper.readTree("""
                {"context_id":"7bf812e13cd9431974330c0995e3db8d","question":"Which?","answer":["A","B"]}
                """);
        var usage = new AblationModel.Usage(10, 2);
        var plan = new AblationModel.Analysis(new RetrievalPlanResponse(MULTI_HOP, List.of("a"), List.of()), usage);
        var qa = record(row, "original", usage, 100);
        var flat = new Run(qa, 2, 2, 1, Map.of(), List.of(), 2, 1, 2, 5);
        var hkg = new Run(qa, 4, 5, 2, Map.of(), List.of(), 7, 5, 3, 10);
        var pair = new Pair(1, "test", plan, 5, 3, 100, Map.of("M0", flat, "M1", hkg));
        var snapshot = new FixedSnapshot(pair, "A🌏BCD");
        validateSource(row, pair, 1, "test");
        var llm = mock(AblationModel.class);
        when(llm.tokens(anyString())).thenAnswer(invocation -> {
            String text = invocation.getArgument(0);
            return text.codePointCount(0, text.length());
        });
        when(llm.answer("Which?", "A🌏", usage)).thenReturn(new AblationModel.Reply("new", usage));
        var path = dir.resolve("matched.json");
        var result = mixMatched(row, snapshot, "hash", path, llm);
        assertEquals("A🌏", result.evidenceText());
        assertEquals(2, result.evidenceTokens());
        assertEquals(4, result.toolCalls());
        assertEquals("A; B", result.qa().goldAnswer);
        assertEquals(24, result.qa().totalTokens);
        assertEquals("new", mixMatched(row, snapshot, "hash", path, llm).qa().predAnswer);
        verify(llm, times(1)).answer(anyString(), anyString(), any());
        assertThrows(AssertionError.class, () -> mixMatched(row, snapshot, "changed", path, llm));
        assertEquals("", AdaptiveAblation.fit("long", String::length, 0).text());
        exportRows(dir, "M1-Matched_QA", List.of(result.qa()));
        assertNull(mapper.readValue(Files.readString(dir.resolve("HKGRAG_Hierarchical_QA.jsonl")), EvalRecord.class).type);
    }

    private final EntityService entities = mock(EntityService.class);
    private final Neo4jService graph = mock(Neo4jService.class);
    private final FileService files = mock(FileService.class);
    private final ClusterService clusters = mock(ClusterService.class);
    private final EmbeddingModel vectors = mock(EmbeddingModel.class);

    private FixedRetrievalService fixture() {
        var entity = new DoEntity();
        entity.setEntityId("e");
        when(entities.hybridSearchEntityList(List.of("a"), 5)).thenReturn(List.of(entity));
        when(graph.findNodeByEntitiesIdAndLabel(List.of("e"), "内容实体")).thenReturn(List.of(
                Map.of("entityId", "e", "entityName", "实体A", "fileId", "secret", "chunkId", "hidden")));
        when(vectors.embed("q")).thenReturn(new float[]{1, 0});
        when(vectors.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(text -> text.contains("正文") ? new float[]{1, 0} : new float[]{0, 1}).toList();
        });
        return new FixedRetrievalService(entities, graph, files, clusters, vectors,
                s -> s.codePointCount(0, s.length()));
    }

    @Test
    void matchedRestoresHistoricalChunkByFileAndChunkId() {
        var service = fixture();
        String file = "3d79fd0f-7131-4ad6-9401-78bff2de566d";
        String id = "6327F6587BDED93CDD442D56CD47880A";
        var plan = new RetrievalPlanResponse(SPECIFIC_DETAIL, List.of("a"), List.of("t"));
        var original = List.of("chunk:" + file + "/" + id, "entity:e");
        when(files.getFilesById(List.of(file))).thenReturn(List.of(
                new DoFile(file, "other", "标题", "干扰"), new DoFile(file, id, "标题", "正文")));
        var matched = service.retrieveMatched("q", plan, original, 10, 5);
        assertEquals("标题\n正文", matched.result().text());
        assertEquals(original.subList(0, 1), matched.result().evidenceIds());
        assertFalse(matched.sameRanking());
        assertTrue(matched.result().toolHits().get("searchFileByQuery").isEmpty());
        when(files.getFilesById(List.of(file))).thenReturn(List.of(new DoFile(file, "other", "标题", "干扰")));
        assertThrows(IllegalStateException.class, () -> service.retrieveMatched("q", plan, original, 10, 5));
    }

    @Test
    void matchedKeepsOriginalOrderAndOnlyCutsFinalItem() {
        var service = fixture();
        var plan = new RetrievalPlanResponse(GLOBAL_ABSTRACT, List.of("a"), List.of("t"));
        when(files.vectorSearchByContent("q", 5)).thenReturn(List.of(new DoFile("f", "c", "标题", "正文")));
        var ids = List.of("entity:e", "chunk:f/c");
        var matched = service.retrieveMatched("q", plan, ids, 10, 7);
        assertFalse(matched.sameRanking());
        assertTrue(matched.lastItemTruncated());
        assertEquals(ids, matched.result().evidenceIds());
        assertEquals("实体A\n\n标题", matched.result().text());
        assertEquals(7, matched.result().tokens());
        var exact = service.retrieveMatched("q", plan, ids, 10, 3);
        assertFalse(exact.lastItemTruncated());
        assertEquals(List.of("entity:e"), exact.result().evidenceIds());
        assertThrows(IllegalStateException.class, () -> service.retrieveMatched("q", plan, ids, 12, 7));
    }

    @Test
    void matchedCheckpointRoundTripPreservesBudgetAndUsage() throws IOException {
        var usage = new AblationModel.Usage(100, 30);
        var result = new Run(new EvalRecord(), 4, 500, 30, Map.of(), List.of("entity:e"), 10, 9, 3, 111);
        var saved = new MatchedRow(1, "hash", 500, true, true, true, 1, usage, result);
        var loaded = mapper.readValue(mapper.writeValueAsBytes(saved), MatchedRow.class);
        assertEquals(loaded.budget(), loaded.run().evidenceTokens());
        assertEquals(usage, loaded.newUsage());
        assertEquals(1, loaded.newLlmCalls());
    }

    @Test
    void flatUsesOnlyEntitiesEvenForGlobalQuestions() {
        var plan = new RetrievalPlanResponse(GLOBAL_ABSTRACT, List.of("a"), List.of("t"));
        when(graph.findTriplesByEntityIds(List.of("e"), 10, true)).thenReturn(List.of(
                Map.of("sourceName", "A", "relationType", "关联", "targetName", "B", "sourceId", "e", "targetId", "b")));
        var evidence = fixture().retrieve("q", plan, FLAT, 4096);
        assertEquals(Set.of("searchEntityByName", "getEntityTriples"), evidence.toolHits().keySet());
        assertEquals("实体A\n\nA — 关联 — B", evidence.text());
        verifyNoInteractions(files, clusters);
        verify(graph).findTriplesByEntityIds(List.of("e"), 10, true);
    }

    @Test
    void hierarchicalAlwaysUsesFourRoutesDeduplicatesAndRanksBeforePacking() {
        var plan = new RetrievalPlanResponse(SPECIFIC_DETAIL, List.of("a"), List.of("t"));
        var file = new DoFile("f", "c", "标题", "正文");
        var cluster = new DoCluster();
        cluster.setClusterId("t1");
        cluster.setClusterName("主题");
        cluster.setDescription("描述");
        when(files.vectorSearchByContent("q", 5)).thenReturn(List.of(file));
        when(clusters.batchHybridSearchByNameAndDescription(List.of("t"), 5)).thenReturn(List.of(cluster));
        when(graph.findFileByEntitiesId(List.of("t1"))).thenReturn(List.of(Map.of("fileId", "f", "entityId", "other")));
        when(files.searchFilesByIds("q", List.of("f"), 5)).thenReturn(List.of(file));
        var evidence = fixture().retrieve("q", plan, HIERARCHICAL, 5);
        assertEquals(4, evidence.toolHits().size());
        assertEquals(List.of("cluster:t1", "chunk:f/c"), evidence.toolHits().get("searchFileByTopic"));
        assertEquals(3, evidence.candidateCount());
        assertEquals("标题\n正文", evidence.text());
        assertEquals(5, evidence.tokens());
        verify(graph).findTriplesByEntityIds(List.of("e"), 10, false);
    }

    @Test
    void overlongFirstItemRespectsUnicodeBoundary() {
        var service = fixture();
        when(graph.findNodeByEntitiesIdAndLabel(List.of("e"), "内容实体"))
                .thenReturn(List.of(Map.of("entityId", "e", "entityName", "A🌏B")));
        var evidence = service.retrieve("q", new RetrievalPlanResponse(MULTI_HOP, List.of("a"), List.of()), FLAT, 2);
        assertEquals("A🌏", evidence.text());
        assertEquals(2, evidence.tokens());
    }

    @Test
    void oneAnalysisAndTwoAnswersAreChargedOncePerPair() throws IOException {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var llm = new AblationModel(builder.build(), "qwen", new PromptConfig(), mapper);
        String plan = mapper.writeValueAsString(new RetrievalPlanResponse(GLOBAL_ABSTRACT, List.of("a"), List.of("t")));
        for (String content : List.of(plan, "flat", "hierarchical")) {
            server.expect(requestTo("/tokenize")).andRespond(withSuccess("{\"count\":100}", MediaType.APPLICATION_JSON));
            String response = mapper.writeValueAsString(Map.of(
                    "usage", Map.of("prompt_tokens", 100, "completion_tokens", 10, "total_tokens", 110),
                    "choices", List.of(Map.of("message", Map.of("content", content)))));
            server.expect(requestTo("/v1/chat/completions"))
                    .andExpect(jsonPath("$.max_tokens").value(content.equals(plan) ? 512 : 1024))
                    .andExpect(jsonPath("$.temperature").value(0.0))
                    .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        }
        var row = mapper.readTree("{\"question\":\"q\",\"answer\":\"gold\",\"type\":\"SUMMARY_LEVEL\"}");
        var pair = compare(row, 1, "qwen", llm, fixture(), new Calls());
        server.verify();
        assertEquals(3, pair.physicalLlmCalls());
        assertEquals(330, pair.physicalTotalTokens());
        assertEquals("flat", pair.runs().get("M0").qa().predAnswer);
        assertEquals("hierarchical", pair.runs().get("M1").qa().predAnswer);
        assertEquals(220, pair.runs().get("M0").qa().totalTokens);
        assertEquals(220, mapper.valueToTree(pair).at("/runs/M1/qa/totalTokens").asInt());
    }

    @Test
    void originalTripleLookupKeepsFullGraphAndOriginalOrdering() {
        var db = mock(Neo4jClient.class);
        when(db.query(anyString())).thenThrow(new IllegalStateException("offline"));
        var service = new Neo4jService(db);
        assertThrows(IllegalStateException.class, () -> service.findTriplesByEntityIds(List.of("e"), 10));
        verify(db).query(argThat((String q) -> q.contains("MATCH (n)-[r]-(neighbor)")
                && q.contains("size([(neighbor)-[]-() | 1])")
                && q.contains("ORDER BY isContentEntity DESC, neighborDegree DESC\nLIMIT $limit")));
    }

    @Test
    void flatQueryAlsoRestrictsDegreeAndCountsRequests() {
        var calls = new Calls();
        var db = mock(Neo4jClient.class);
        when(db.query(anyString())).thenThrow(new IllegalStateException("offline"));
        var service = new Neo4jService(calls.counted(Neo4jClient.class, db));
        assertThrows(IllegalStateException.class, () -> service.findTriplesByEntityIds(List.of("e"), 10, true));
        verify(db).query(argThat((String q) -> q.contains("(n:内容实体)-[r]-(neighbor:内容实体)")
                && q.contains("(neighbor)-[]-(:内容实体)")));
        assertEquals(1, calls.neo);
        assertThrows(IllegalStateException.class, calls::check);
        calls.reset();
        calls.check();
        assertEquals(0, calls.neo);
    }

    @Test
    void vllmReceivesFixedLengthJsonForBothTokenizationFormatsAndChat() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new java.util.concurrent.CopyOnWriteArrayList<JsonNode>();
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                byte[] body = exchange.getRequestBody().readAllBytes();
                if (!"POST".equals(exchange.getRequestMethod()) || !"HTTP/1.1".equals(exchange.getProtocol())
                        || !"application/json".equals(headers.getFirst("Content-Type"))
                        || !String.valueOf(body.length).equals(headers.getFirst("Content-Length"))
                        || headers.containsKey("Transfer-Encoding") || body.length == 0) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                requests.add(mapper.readTree(body));
                String response = switch (exchange.getRequestURI().getPath()) {
                    case "/tokenize" -> "{\"count\":100}";
                    case "/v1/chat/completions" -> """
                            {"usage":{"prompt_tokens":100,"completion_tokens":2,"total_tokens":102},
                             "choices":[{"message":{"content":"回答"}}]}
                            """;
                    default -> "{}";
                };
                byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var client = AblationModel.vllmClient("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "test");
            var model = new AblationModel(client, "qwen", new PromptConfig(), mapper);
            assertEquals(100, model.tokens("中文证据"));
            assertEquals("回答", model.answer("几点考试？", "中文证据", new AblationModel.Usage(10, 5)).content());
            assertEquals(3, requests.size());
            assertEquals("中文证据", requests.get(0).path("prompt").asText());
            assertTrue(requests.get(1).at("/messages/0/content").asText().contains("几点考试？"));
            assertEquals(requests.get(1).get("messages"), requests.get(2).get("messages"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsBudgetOverrunBeforeGeneration() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var model = new AblationModel(builder.build(), "qwen", new PromptConfig(), mapper);
        server.expect(requestTo("/tokenize")).andRespond(withSuccess("{\"count\":10900}", MediaType.APPLICATION_JSON));
        assertThrows(IllegalStateException.class, () -> model.answer("q", "", new AblationModel.Usage(100, 10)));
        server.verify();
    }

    @Test
    void mixReferencesAndSharedPlanCostArePreserved() throws IOException {
        var row = mapper.readTree("{\"question\":\"q\",\"answer\":[\"one\",\"two\"],\"context_id\":\"ctx\"}");
        var usage = new AblationModel.Usage(10, 2).plus(new AblationModel.Usage(20, 5));
        var result = record(row, "prediction", usage, 10);
        assertEquals("one; two", result.goldAnswer);
        assertEquals("ctx", result.fileId);
        assertEquals(2, result.llmCalls);
        assertEquals(37, result.totalTokens);
    }
}
