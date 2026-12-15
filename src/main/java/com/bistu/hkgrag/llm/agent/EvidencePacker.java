package com.bistu.hkgrag.llm.agent;

import com.bistu.hkgrag.dao.milvus.model.DoFile;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索证据装填器。
 *
 * 按“整篇优先 → 句子边界摘录 → 索引行”三级降级，
 * 在给定字符预算内尽量保留完整文档，不切碎句子，也不静默丢弃文档。
 */
public final class EvidencePacker {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 单条索引行的最大字符数 */
    private static final int INDEX_LINE_MAX = 120;

    /** 索引段预留上限占总预算的比例 */
    private static final double INDEX_RESERVE_RATIO = 0.2;

    /** 剩余额度低于此值不再摘录，直接降级为索引行 */
    private static final int MIN_EXCERPT = 500;

    /** 摘录时向前寻找句子边界的最大回退比例 */
    private static final double BOUNDARY_BACKTRACK_RATIO = 0.4;

    /** 索引行展示的正文开头字数 */
    private static final int INDEX_PREVIEW_CHARS = 60;

    /** 省略说明 / 计数行的固定预留 */
    private static final int FOOTER_RESERVE = 200;

    /** 摘录时给“其余 N 字已省略”这行提示预留的字符数 */
    private static final int OMIT_NOTE_RESERVE = 40;

    private static final String[] SENTENCE_ENDINGS = {"。", "！", "？", "；", "\n", ".", "!", "?", ";"};
    private static final String[] SOFT_ENDINGS = {"，", ",", "、", " "};

    private EvidencePacker() {
    }

    /**
     * 装填结果。
     *
     * @param text    可直接拼入 prompt 的文本
     * @param total   去重后的文档总数
     * @param full    完整装入的篇数
     * @param excerpt 摘录（句子边界截断）的篇数
     * @param indexed 仅保留索引行的篇数
     */
    public record Packed(String text, int total, int full, int excerpt, int indexed) {

        /** 供模型和日志使用的装填统计行 */
        public String countLine() {
            return String.format("共%d篇：完整%d篇 / 摘录%d篇 / 索引%d篇", total, full, excerpt, indexed);
        }
    }

    // ==================== 核心：按预算装填文档 ====================

    /**
     * 在给定字符预算内装填文档列表。
     *
     * <p>规则：</p>
     * <ol>
     *   <li>按 {@code fileId + chunkId} 去重，保持传入顺序（即相关性顺序）</li>
     *   <li>先为索引行和计数行预留预算，剩余部分用于正文</li>
     *   <li>能整篇装下则整篇装入；放不下但剩余额度 ≥ {@link #MIN_EXCERPT} 时，
     *       在句子边界（{@code 。！？；\n} 等）处截断并注明省略字数</li>
     *   <li>额度不足的文档降级为索引行（文件名 + 主题 + 正文开头），保证模型知道“还有几篇没看到”</li>
     * </ol>
     *
     * @param files       检索结果文档列表，可为 null
     * @param budgetChars 输出文本的最大字符数
     * @return 装填结果，永不为 null
     */
    public static Packed packFiles(List<DoFile> files, int budgetChars) {
        if (files == null || files.isEmpty() || budgetChars <= 0) {
            return new Packed("", 0, 0, 0, 0);
        }

        // 1. 去重，保持相关性顺序
        Map<String, DoFile> unique = new LinkedHashMap<>();
        for (DoFile file : files) {
            if (file == null) {
                continue;
            }
            String key = safe(file.getFileId()) + "|" + safe(file.getChunkId());
            unique.putIfAbsent(key, file);
        }
        List<DoFile> list = new ArrayList<>(unique.values());
        int total = list.size();
        if (total == 0) {
            return new Packed("", 0, 0, 0, 0);
        }

        // 2. 预留索引段与计数行的预算
        int indexReserve = Math.min(total * INDEX_LINE_MAX, (int) (budgetChars * INDEX_RESERVE_RATIO))
                + FOOTER_RESERVE;
        int contentBudget = Math.max(budgetChars - indexReserve, (int) (budgetChars * 0.6));

        StringBuilder sb = new StringBuilder(Math.min(budgetChars, 8192));
        List<DoFile> indexed = new ArrayList<>();
        int used = 0;
        int full = 0;
        int excerpt = 0;

        // 3. 逐篇装填
        for (int i = 0; i < total; i++) {
            DoFile file = list.get(i);
            String content = file.getContent() != null ? file.getContent() : "";
            String header = "相关文档" + (i + 1) + "：\n"
                    + "文档名：" + safe(file.getFileName()) + "\n"
                    + "文档内容：";
            int entryLen = header.length() + content.length() + 2;

            if (used + entryLen <= contentBudget) {
                sb.append(header).append(content).append("\n\n");
                used += entryLen;
                full++;
                continue;
            }

            int available = contentBudget - used - header.length() - OMIT_NOTE_RESERVE;
            if (available >= MIN_EXCERPT && content.length() > available) {
                String cut = cutAtBoundary(content, available);
                sb.append(header).append(cut)
                        .append("\n（该文档其余").append(content.length() - cut.length()).append("字已省略）\n\n");
                used += header.length() + cut.length() + OMIT_NOTE_RESERVE + 2;
                excerpt++;
            } else {
                indexed.add(file);
            }
        }

        // 4. 索引段：让模型知道还有哪些文档没展开
        if (!indexed.isEmpty()) {
            sb.append("【以下").append(indexed.size())
                    .append("篇文档因篇幅限制未展开（可依据文件名或主题再次检索）】\n");
            for (int i = 0; i < indexed.size(); i++) {
                String line = buildIndexLine(indexed.get(i));
                if (sb.length() + line.length() + 1 + 60 > budgetChars) {
                    sb.append("- ……另").append(indexed.size() - i).append("篇未列出\n");
                    break;
                }
                sb.append(line).append('\n');
            }
        }

        // 5. 统计行：仅在确有省略时输出，避免无谓占用预算
        Packed packed = new Packed(sb.toString(), total, full, excerpt, indexed.size());
        if (excerpt > 0 || !indexed.isEmpty()) {
            sb.append("【").append(packed.countLine()).append("】\n");
        }
        return new Packed(sb.toString(), total, full, excerpt, indexed.size());
    }

    private static String buildIndexLine(DoFile file) {
        String prefix = "- " + safe(file.getFileName());
        String topicPart = safe(file.getTopic()).isEmpty() ? "" : "｜主题：" + safe(file.getTopic());
        String previewPart = safe(file.getContent()).isEmpty()
                ? ""
                : "｜开头：" + preview(file.getContent(), INDEX_PREVIEW_CHARS);

        String line = prefix + topicPart + previewPart;
        if (line.length() > INDEX_LINE_MAX) {
            line = prefix + topicPart;
        }
        if (line.length() > INDEX_LINE_MAX) {
            line = prefix;
        }
        if (line.length() > INDEX_LINE_MAX) {
            line = line.substring(0, INDEX_LINE_MAX);
        }
        return line;
    }

    private static String preview(String content, int limit) {
        String flat = content.replaceAll("\\s+", " ").trim();
        if (flat.length() <= limit) {
            return flat;
        }
        return flat.substring(0, limit) + "…";
    }

    // ==================== 非文档内容（实体 / 三元组）的边界截断 ====================

    /**
     * 按句子边界截断任意文本，超限时补一句省略说明。
     * 用于实体属性、三元组等结构化文本，避免把一句话切成两半。
     */
    public static String truncateAtBoundary(String text, int limit) {
        return truncateAtBoundary(text, limit, null);
    }

    /**
     * 按句子边界截断任意文本，并使用自定义的省略提示。
     *
     * @param note 省略提示文案，为 null 时使用默认文案
     */
    public static String truncateAtBoundary(String text, int limit, String note) {
        if (text == null) {
            return "";
        }
        if (text.length() <= limit) {
            return text;
        }
        String cut = cutAtBoundary(text, limit);
        String message = note != null
                ? note
                : "内容过长已截断，其余" + (text.length() - cut.length()) + "字省略";
        return cut + "\n...[" + message + "]";
    }

    /**
     * 从 [limit × 0.6, limit] 区间内向前寻找最近的句子边界并截断；
     * 找不到句末标点时退一步找逗号/空格；仍找不到则硬切在 limit 处。
     */
    private static String cutAtBoundary(String content, int limit) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        if (content.length() <= limit) {
            return content;
        }
        int lower = Math.max(1, (int) (limit * (1 - BOUNDARY_BACKTRACK_RATIO)));

        for (int i = limit; i > lower; i--) {
            char c = content.charAt(i - 1);
            for (String ending : SENTENCE_ENDINGS) {
                if (c == ending.charAt(0)) {
                    return content.substring(0, i);
                }
            }
        }
        for (int i = limit; i > lower; i--) {
            char c = content.charAt(i - 1);
            for (String ending : SOFT_ENDINGS) {
                if (c == ending.charAt(0)) {
                    return content.substring(0, i);
                }
            }
        }
        return content.substring(0, limit);
    }

    // ==================== EvidenceStore JSON → DoFile 列表 ====================

    /**
     * 从 EvidenceStore 保存的 JSON 还原文档列表。
     * 支持 {@code List<DoFile>}（searchFileByQuery）与 {@code Map{"clusters":..., "files":...}}
     * （searchFileByTopic）两种格式。
     *
     * @return 文档列表；不是文档类证据（如实体、三元组）或解析失败时返回 null
     */
    public static List<DoFile> parseFiles(String evidenceJson) {
        if (evidenceJson == null || evidenceJson.isBlank()) {
            return null;
        }
        String trimmed = evidenceJson.trim();

        if (trimmed.startsWith("[")) {
            try {
                List<DoFile> list = MAPPER.readValue(trimmed, new TypeReference<List<DoFile>>() {
                });
                if (list != null && !list.isEmpty()) {
                    return list;
                }
            } catch (Exception ignored) {
                // 不是 List<DoFile>，交给下面的分支或返回 null
            }
            return null;
        }

        if (trimmed.startsWith("{")) {
            try {
                Map<String, Object> combined = MAPPER.readValue(
                        trimmed, new TypeReference<Map<String, Object>>() {
                        });
                if (combined != null && combined.containsKey("files")) {
                    String filesJson = MAPPER.writeValueAsString(combined.get("files"));
                    List<DoFile> list = MAPPER.readValue(filesJson, new TypeReference<List<DoFile>>() {
                    });
                    if (list != null && !list.isEmpty()) {
                        return list;
                    }
                }
            } catch (Exception ignored) {
                // 非文档类证据
            }
        }
        return null;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
