package com.bistu.hkgrag.llm.service;

import com.bistu.hkgrag.dao.milvus.model.DoCluster;
import com.bistu.hkgrag.dao.milvus.model.DoEntity;
import com.bistu.hkgrag.dao.milvus.model.DoFile;
import com.bistu.hkgrag.dao.milvus.service.ClusterService;
import com.bistu.hkgrag.dao.milvus.service.EntityService;
import com.bistu.hkgrag.dao.milvus.service.FileService;
import com.bistu.hkgrag.dao.neo4j.service.Neo4jService;
import com.bistu.hkgrag.llm.agent.QuestionAnalysisAgent.RetrievalPlanResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.embedding.EmbeddingModel;

import java.io.IOException;
import java.util.*;
import java.util.function.ToIntFunction;

import static com.bistu.hkgrag.llm.agent.RetrievalTools.*;

/** 固定检索不经过工具决策模型。直接读取各工具的底层数据，避免摘要和字符截断影响排序。 */
public class FixedRetrievalService {
    public enum GraphMode { FLAT, HIERARCHICAL }

    public record Evidence(String id, String text) {}
    public record Result(String text, int tokens, List<String> evidenceIds,
                         Map<String, List<String>> toolHits, int candidateCount) {}

    private final EntityService entities;
    private final Neo4jService graph;
    private final FileService files;
    private final ClusterService clusters;
    private final EmbeddingModel embedding;
    private final ToIntFunction<String> countTokens;

    public FixedRetrievalService(EntityService entities, Neo4jService graph, FileService files,
                                 ClusterService clusters, EmbeddingModel embedding,
                                 ToIntFunction<String> countTokens) {
        this.entities = entities;
        this.graph = graph;
        this.files = files;
        this.clusters = clusters;
        this.embedding = embedding;
        this.countTokens = countTokens;
    }

    public Result retrieve(String question, RetrievalPlanResponse plan, GraphMode mode, int evidenceBudget) {
        return rerank(question, routes(question, plan, mode), evidenceBudget);
    }

    private Map<String, List<Evidence>> routes(String question, RetrievalPlanResponse plan, GraphMode mode) {
        Map<String, List<Evidence>> routes = new LinkedHashMap<>();
        // 两个逻辑工具共享一次实体定位，实际数据库请求另外计数。Milvus entity 表只存内容实体。
        List<String> ids = entities.hybridSearchEntityList(plan.keywords(), 5).stream()
                .map(DoEntity::getEntityId).filter(Objects::nonNull).distinct().toList();
        var nodes = graph.findNodeByEntitiesIdAndLabel(ids, "内容实体");
        var byId = new HashMap<String, Map<String, Object>>();
        nodes.forEach(node -> byId.put(node.get("entityId").toString(), node));
        var anchors = ids.stream().filter(byId::containsKey).toList();
        routes.put(TOOL_SEARCH_ENTITY_BY_NAME, anchors.stream().map(byId::get)
                .map(FixedRetrievalService::entity).toList());
        var triples = graph.findTriplesByEntityIds(anchors, 10, mode == GraphMode.FLAT);
        routes.put(TOOL_GET_ENTITY_TRIPLES, triples.stream().map(FixedRetrievalService::triple).toList());

        if (mode == GraphMode.HIERARCHICAL) {
            routes.put(TOOL_SEARCH_FILE_BY_QUERY, chunks(files.vectorSearchByContent(question, 5)));
            routes.put(TOOL_SEARCH_FILE_BY_TOPIC, topicEvidence(question, plan.topics()));
        }
        return routes;
    }

    /** 仅转换已调用工具写入 EvidenceStore 的原始结果，不额外检索。 */
    public static List<Evidence> toolEvidence(String toolName, String raw, ObjectMapper mapper) throws IOException {
        if (raw == null || raw.isBlank()) return List.of();
        JsonNode data = mapper.readTree(raw);
        if (data.isNull()) return List.of();
        var result = new ArrayList<Evidence>();
        var nodes = mapper.readerFor(new TypeReference<List<Map<String, Object>>>() {});
        switch (toolName) {
            case TOOL_SEARCH_ENTITY_BY_NAME, TOOL_GET_ENTITY_TRIPLES -> {
                boolean withTriples = TOOL_GET_ENTITY_TRIPLES.equals(toolName);
                var matches = withTriples ? data.path("matchedEntities") : data;
                List<Map<String, Object>> entities = nodes.readValue(requireRows(matches, "entityId"));
                for (var node : entities) result.add(entity(node));
                if (withTriples) {
                    List<Map<String, Object>> triples = nodes.readValue(requireRows(data.path("triples"),
                            "sourceId", "relationType", "targetId"));
                    for (var relation : triples) result.add(triple(relation));
                }
            }
            case TOOL_SEARCH_FILE_BY_QUERY, TOOL_SEARCH_FILE_BY_TOPIC -> {
                if (TOOL_SEARCH_FILE_BY_TOPIC.equals(toolName)) {
                    List<DoCluster> clusters = mapper.readerForListOf(DoCluster.class)
                            .readValue(requireRows(data.path("clusters"), "clusterId"));
                    for (var hit : clusters) result.add(cluster(hit));
                    data = data.path("files");
                }
                List<DoFile> files = mapper.readerForListOf(DoFile.class)
                        .readValue(requireRows(data, "fileId", "chunkId", "content"));
                result.addAll(chunks(files));
            }
            default -> throw new IllegalArgumentException("未知检索工具 " + toolName);
        }
        return result;
    }

    // 缺失的 ID 会导致多条证据在去重时被静默合并。
    private static JsonNode requireRows(JsonNode rows, String... keys) throws IOException {
        if (!rows.isArray()) throw new IOException("工具证据缺少数组 " + Arrays.toString(keys));
        for (var row : rows) {
            for (String key : keys) {
                if (row.path(key).asText("").isBlank()) throw new IOException("工具证据缺少字段 " + key);
            }
        }
        return rows;
    }

    // 仅投影语义属性，禁止来源文档、分块 ID 等元数据进入答案上下文。
    private static Evidence entity(Map<String, Object> node) {
        return new Evidence("entity:" + node.get("entityId"), String.join(" | ", fields(node,
                "entityName", "entityType", "entityDescription", "entityInfo")));
    }

    private static Evidence triple(Map<String, Object> t) {
        return new Evidence("triple:" + t.get("sourceId") + "/" + t.get("relationType") + "/" + t.get("targetId"),
                String.join(" — ", fields(t, "sourceName", "relationType", "targetName")));
    }

    private static Evidence cluster(DoCluster hit) {
        return new Evidence("cluster:" + hit.getClusterId(), hit.getClusterName() + " | " + hit.getDescription());
    }

    public record Matched(Result result, boolean lastItemTruncated, boolean sameRanking) {}

    /** 回放原 M1 的证据顺序，核对 ID 和全文 Token 后，仅改变装填预算。 */
    public Matched retrieveMatched(String question, RetrievalPlanResponse plan, List<String> originalIds,
                                   int originalTokens, int targetTokens) {
        var routes = routes(question, plan, GraphMode.HIERARCHICAL);
        var current = rerank(question, routes, Integer.MAX_VALUE);
        Map<String, String> texts = new HashMap<>();
        routes.values().forEach(items -> items.forEach(e -> texts.putIfAbsent(e.id(), e.text())));
        // 向量召回的 Top-K 可能变化。只按原记录的复合 ID 回查，保持原始排序和本次工具命中记录。
        var missingFiles = originalIds.stream().filter(id -> !texts.containsKey(id) && id.startsWith("chunk:"))
                .map(id -> UUID.fromString(id.substring("chunk:".length(), id.indexOf('/'))).toString())
                .distinct().toList();
        if (!missingFiles.isEmpty()) {
            for (var chunk : chunks(files.getFilesById(missingFiles))) {
                texts.putIfAbsent(chunk.id(), chunk.text());
            }
        }
        var missing = originalIds.stream().filter(id -> !texts.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("原 M1 证据无法回放，请检查知识库版本：" + missing);
        }
        List<String> parts = originalIds.stream().map(texts::get).toList();
        String full = String.join("\n\n", parts);
        if (targetTokens <= 0 || targetTokens > originalTokens || countTokens.applyAsInt(full) != originalTokens) {
            throw new IllegalStateException("原 M1 证据长度或匹配预算不一致");
        }
        boolean same = current.evidenceIds().size() >= originalIds.size()
                && current.evidenceIds().subList(0, originalIds.size()).equals(originalIds);
        // 按 Unicode 码点截取，避免把代理对截断。对实际发送的字符串重新分词。
        int lo = 0, hi = full.codePointCount(0, full.length()) + 1;
        while (lo + 1 < hi) {
            int mid = (lo + hi) / 2;
            String prefix = full.substring(0, full.offsetByCodePoints(0, mid)).stripTrailing();
            if (prefix.isEmpty() || countTokens.applyAsInt(prefix) <= targetTokens) lo = mid;
            else hi = mid;
        }
        String text = full.substring(0, full.offsetByCodePoints(0, lo)).stripTrailing();
        int used = text.isEmpty() ? 0 : countTokens.applyAsInt(text);
        if (used > targetTokens || used < targetTokens * 0.99) {
            throw new IllegalStateException("证据预算偏差超过 1%: " + used + "/" + targetTokens);
        }
        int end = 0, n = 0;
        while (end < text.length()) {
            end += (n == 0 ? 0 : 2) + parts.get(n++).length();
        }
        return new Matched(new Result(text, used, originalIds.subList(0, n), current.toolHits(),
                current.candidateCount()), end > text.length(), same);
    }

    private List<Evidence> topicEvidence(String question, List<String> topics) {
        List<DoCluster> hits = clusters.batchHybridSearchByNameAndDescription(topics, 5);
        List<Evidence> result = new ArrayList<>();
        for (DoCluster hit : hits) {
            result.add(cluster(hit));
        }
        List<String> ids = hits.stream().map(DoCluster::getClusterId).distinct().toList();
        if (!ids.isEmpty()) {
            var docs = graph.findFileByEntitiesId(ids);
            var fileIds = docs.stream().map(doc -> fields(doc, "fileId", "entityId", "id").stream()
                    .findFirst().orElseThrow(() -> new IllegalStateException("文档节点缺少 ID")))
                    .distinct().sorted().toList();
            // 无跨层命中时不重复全库检索，以免把普通向量检索算成主题命中。
            if (!fileIds.isEmpty()) {
                result.addAll(chunks(files.searchFilesByIds(question, fileIds, 5)));
            }
        }
        return result;
    }

    private static List<String> fields(Map<String, ?> node, String... keys) {
        return Arrays.stream(keys).map(node::get).filter(Objects::nonNull)
                .map(Object::toString).filter(s -> !s.isBlank()).toList();
    }

    private static List<Evidence> chunks(List<DoFile> hits) {
        return hits.stream().map(f -> new Evidence("chunk:" + f.getFileId() + "/" + f.getChunkId(),
                Objects.toString(f.getFileName(), "") + "\n" + f.getContent())).toList();
    }

    /** 对固定检索和自适应检索的候选证据使用相同的去重、向量排序和 Token 装填规则。 */
    public Result rerank(String question, Map<String, List<Evidence>> routes, int budget) {
        Map<String, List<String>> hits = new LinkedHashMap<>();
        Map<String, Evidence> unique = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        routes.forEach((name, items) -> {
            hits.put(name, items.stream().map(Evidence::id).toList());
            for (var item : items) {
                if (!item.text().isBlank() && seen.add(item.text().strip())) {
                    unique.putIfAbsent(item.id(), item);
                }
            }
        });
        if (unique.isEmpty()) return new Result("", 0, List.of(), hits, 0);

        var items = List.copyOf(unique.values());
        float[] query = embedding.embed(question);
        record Ranked(Evidence item, double score) {}
        List<Ranked> ranked = new ArrayList<>();
        for (int i = 0; i < items.size(); i += 8) {
            var batch = items.subList(i, Math.min(items.size(), i + 8));
            var vectors = embedding.embed(batch.stream().map(Evidence::text).toList());
            for (int k = 0; k < batch.size(); k++) {
                ranked.add(new Ranked(batch.get(k), cosine(query, vectors.get(k))));
            }
        }
        ranked.sort(Comparator.comparingDouble(Ranked::score).reversed().thenComparing(r -> r.item().id()));
        var selected = ranked.stream().limit(30).map(Ranked::item).toList();
        // 对拼接后的文本计数，包含分隔符。优先保留完整证据，首条超长时按 Unicode 码点截取。
        String text = String.join("\n\n", selected.stream().map(Evidence::text).toList());
        int tokens = countTokens.applyAsInt(text);
        int n = selected.size();
        if (tokens > budget) {
            int lo = 0, hi = n;
            while (lo + 1 < hi) {
                int mid = (lo + hi) / 2;
                String prefix = String.join("\n\n", selected.subList(0, mid).stream().map(Evidence::text).toList());
                if (countTokens.applyAsInt(prefix) <= budget) lo = mid;
                else hi = mid;
            }
            n = lo;
            if (n > 0) {
                text = String.join("\n\n", selected.subList(0, n).stream().map(Evidence::text).toList());
            } else {
                String first = selected.get(0).text();
                hi = first.codePointCount(0, first.length()) + 1;
                while (lo + 1 < hi) {
                    int mid = (lo + hi) / 2;
                    if (countTokens.applyAsInt(first.substring(0, first.offsetByCodePoints(0, mid))) <= budget) lo = mid;
                    else hi = mid;
                }
                text = first.substring(0, first.offsetByCodePoints(0, lo));
                n = text.isEmpty() ? 0 : 1;
            }
            tokens = text.isEmpty() ? 0 : countTokens.applyAsInt(text);
        }
        return new Result(text, tokens, selected.stream().limit(n).map(Evidence::id).toList(), hits, selected.size());
    }

    private static double cosine(float[] a, float[] b) {
        if (a.length != b.length) throw new IllegalStateException("Embedding 维度不一致");
        double dot = 0, aa = 0, bb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            aa += a[i] * a[i];
            bb += b[i] * b[i];
        }
        if (aa == 0 || bb == 0) throw new IllegalStateException("Embedding 返回零向量");
        return dot / Math.sqrt(aa * bb);
    }
}
