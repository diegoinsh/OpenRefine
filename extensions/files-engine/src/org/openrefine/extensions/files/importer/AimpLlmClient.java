package org.openrefine.extensions.files.importer;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jiongche.sdk.aimp.AimpEndpoints;
import com.jiongche.sdk.aimp.AimpFields;
import com.jiongche.sdk.aimp.AimpTransport;
import com.jiongche.sdk.aimp.HttpAimpTransport;
import com.jiongche.sdk.aimp.Multipart;
import com.jiongche.sdk.authz.LicenseGate;
import com.jiongche.sdk.module.ModuleNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AimpLlmClient {

    private static final Logger logger = LoggerFactory.getLogger(AimpLlmClient.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final int CONNECT_TIMEOUT = 30000;
    private static final int READ_TIMEOUT = 120000;
    /**
     * 卷级分件的读超时单独放宽：grounding 引擎在共享基座上生成，整卷 90 余页的起点判定
     * 实测约 137s，按通用 120s 会稳定超时。ollama 引擎本就在 60s 内返回，放宽只是容错。
     */
    private static final int SPLIT_READ_TIMEOUT = 300000;
    /** 异步任务状态查询响应较短，单独设置较小的读取超时，避免网络抖动时长时间阻塞 */
    private static final int STATUS_READ_TIMEOUT = 15000;
    /** 健康检查握手请求很小，用较短超时，避免模块未启动时界面长时间干等 */
    private static final int HEALTH_CONNECT_TIMEOUT = 5000;
    private static final int HEALTH_READ_TIMEOUT = 5000;
    /**
     * 与 AIMP 约定的接口契约版本集合：AIMP `/health` 报告的 api_version 不在此集合内即视为
     * 版本不配套，直接给出明确提示而不是让后续调用出各种怪错误。
     * 接口的请求／响应结构发生不兼容变化时两端同步递增（AIMP 侧 src/__init__.py 的
     * __api_version__），并更新 docs/release-compat.md。
     */
    private static final Set<Integer> SUPPORTED_API_VERSIONS = Set.of(2);
    /**
     * 页内结构特征（可选，AIMP 侧 {@code quality_features}，fv1）：行号/总行数、
     * 是否页首页尾、整行匹配、原文命中次数。依赖 OCR 全文与行序，OR 无法反算，
     * 只能由 AIMP 抽取时算好随结果带出（loop-design §7.1 特征同源）。
     * SDK 的 {@code AimpFields} 尚未收录该键（跨仓发版联动），先在本地定义。
     */
    public static final String QUALITY_FEATURES = "quality_features";
    /**
     * 证据清单解析结果（可选，grounding 路线 {code evidence_list}）：本页为当事人提交的
     * 「证据目录/证据清单」时，AIMP 把表体结构化后随页级结果回传。同 {@link #QUALITY_FEATURES}，
     * SDK 的 {@code AimpFields} 尚未收录，先在本地定义。
     */
    public static final String EVIDENCE_LIST = "evidence_list";
    private final AimpTransport transport;

    public AimpLlmClient(String serviceUrl) {
        this(new HttpAimpTransport(serviceUrl != null && !serviceUrl.trim().isEmpty()
                ? serviceUrl : "http://127.0.0.1:7998"));
    }

    /** 注入传输实现（HTTP / 进程内）；调用方代码不感知传输形态。 */
    public AimpLlmClient(AimpTransport transport) {
        this.transport = transport;
    }

    /** 服务可达性与版本配套性的探测结果 */
    public static class CompatibilityResult {
        /** /health 是否返回 200 */
        public boolean reachable;
        /** AIMP 报告的接口版本是否在本扩展支持范围内 */
        public boolean compatible;
        /** AIMP 报告的接口版本；字段缺失（旧版模块）时为 null */
        public Integer apiVersion;
        /** AIMP 的应用版本与提交，用于提示里指明对端究竟是哪个构建 */
        public String appVersion;
        public String gitSha;
        /** 不可达时的原因（HTTP 状态码或异常信息） */
        public String error;

        /** 本扩展要求的接口版本，形如 "2" */
        public String expectedApiVersions() {
            StringBuilder sb = new StringBuilder();
            for (Integer version : SUPPORTED_API_VERSIONS) {
                if (sb.length() > 0) sb.append('/');
                sb.append(version);
            }
            return sb.toString();
        }

        /** 对端版本的展示串，形如「接口 v2，模块 2.0.0+b4946c2」 */
        public String actualVersion() {
            if (apiVersion == null) return "未知（可能为旧版模块）";
            StringBuilder sb = new StringBuilder("接口 v").append(apiVersion);
            if (appVersion != null && !appVersion.isEmpty()) sb.append("，模块 ").append(appVersion);
            if (gitSha != null && !gitSha.isEmpty() && !"unknown".equals(gitSha)) {
                sb.append('+').append(gitSha);
            }
            return sb.toString();
        }
    }

    /**
     * 握手：GET /health，既判断模块是否可用，也判断**接口版本是否配套**。
     *
     * 版本不配套时的表现往往是一连串莫名其妙的运行时错误（少字段、行为不一致），
     * 故在调用业务接口前先把这件事问清楚，由调用方给出明确提示。
     */
    public CompatibilityResult checkCompatibility() {
        CompatibilityResult result = new CompatibilityResult();
        try {
            AimpTransport.Response response = transport.execute(
                    AimpTransport.Request.get(AimpEndpoints.HEALTH, HEALTH_CONNECT_TIMEOUT, HEALTH_READ_TIMEOUT));
            if (response.status() != 200) {
                result.error = "HTTP " + response.status();
                return result;
            }
            JsonNode json = mapper.readTree(response.text());
            result.reachable = true;
            if (json.hasNonNull(AimpFields.API_VERSION)) result.apiVersion = json.get(AimpFields.API_VERSION).asInt();
            if (json.hasNonNull(AimpFields.VERSION)) result.appVersion = json.get(AimpFields.VERSION).asText();
            if (json.hasNonNull(AimpFields.GIT_SHA)) result.gitSha = json.get(AimpFields.GIT_SHA).asText();
            result.compatible = result.apiVersion != null && SUPPORTED_API_VERSIONS.contains(result.apiVersion);
            return result;
        } catch (Exception e) {
            result.error = e.getMessage() == null ? e.toString() : e.getMessage();
            return result;
        }
    }

    public boolean testConnection() {
        return checkCompatibility().reachable;
    }

    private boolean disableCache;

    public void setDisableCache(boolean disableCache) {
        this.disableCache = disableCache;
    }

    /** 档案门类，随 options.archive_category 传给 AIMP，用于选择该门类的提取规则提示词 */
    private String archiveCategory;

    public void setArchiveCategory(String archiveCategory) {
        this.archiveCategory = archiveCategory;
    }

    /** 专业档案的二级细分类别，随 options.archive_sub_category 传给 AIMP，优先于门类规则 */
    private String archiveSubCategory;

    public void setArchiveSubCategory(String archiveSubCategory) {
        this.archiveSubCategory = archiveSubCategory;
    }

    /**
     * 件内四级细分开关：随 options.four_level_split 传给 AIMP。
     * 仅影响 AIMP 侧「材料首页无题名」的确定性补题名规则，关闭时不下发（旧行为）。
     */
    private boolean fourLevelSplit;
    /** 页间彼此独立（诉讼档案逐页提交）时为 true：每页都按「首页」下发给引擎 */
    private boolean pageIndependent;

    public void setFourLevelSplit(boolean fourLevelSplit) {
        this.fourLevelSplit = fourLevelSplit;
    }

    public void setPageIndependent(boolean pageIndependent) {
        this.pageIndependent = pageIndependent;
    }

    /**
     * 抽取反馈上下文（AIMP → RCP 回传原文片段时用）：本卷所属项目、卷号（案卷号）。
     *
     * <p>AIMP 只拿到单页临时文件，自己推不出项目与卷号，必须由这里带过去；页号另行给出
     * （见 {@link #setFeedbackPageOffset(int)}），最终口径是**卷内绝对页序**。
     */
    private volatile String feedbackProjectId;
    private volatile String feedbackVolumeId;
    /** 卷内页号偏移：PDF 分支每件在卷内的起始页之前累计的页数；图片卷恒为 0。 */
    private volatile int feedbackPageOffset;
    /** AIMP 结果键 → OR 列名（题名/责任者/文号/成文日期/自定义要素名）；片段按列名归档。 */
    private volatile Map<String, String> feedbackFieldNames;

    public void setFeedbackContext(String projectId, String volumeId) {
        this.feedbackProjectId = projectId;
        this.feedbackVolumeId = volumeId;
    }

    public void setFeedbackPageOffset(int pageOffset) {
        this.feedbackPageOffset = Math.max(0, pageOffset);
    }

    public void setFeedbackFieldNames(Map<String, String> fieldNames) {
        this.feedbackFieldNames = fieldNames;
    }

    public Map<String, String> extractContent(String filePath, String keyList) {
        Map<String, String> result = new HashMap<>();
        ExtractPageResult r = extractPage(filePath, keyList, null);
        if (r.success) result.putAll(r.values);
        return result;
    }

    public ExtractPageResult extractPage(String filePath, String keyList, String customElementsJson) {
        return extractPage(filePath, keyList, customElementsJson, null, null);
    }

    public ExtractPageResult extractPage(String filePath, String keyList, String customElementsJson,
                                         Integer currentPage, Integer totalPages) {
        return extractPage(filePath, keyList, customElementsJson, currentPage, totalPages, null);
    }

    /**
     * 提取单页信息。previousExtractionsJson 为卷/件内前面页面的已提取要素
     * （JSON 数组，元素形如 {"page_index":1,"elements":{"title":{"value":"..."}}}），
     * 作为 options.previous_extractions 回传给 AIMP 供提示词参考。
     */
    public ExtractPageResult extractPage(String filePath, String keyList, String customElementsJson,
                                         Integer currentPage, Integer totalPages, String previousExtractionsJson) {
        return extractPage(filePath, keyList, customElementsJson, currentPage, totalPages,
                previousExtractionsJson, false);
    }

    /**
     * 提取单页信息，并可用 {@code forceExtract} 覆盖服务端的判页结论。
     *
     * <p>层3 定向回溯补抽走的就是这条路：件级完整性校验发现某件缺要素时，对它当初被判跳过的页
     * 回抽一次；带上 {@code force_extract=true}，服务端才不会再按分类器把它判成可跳页
     * （否则规划阶段判「必抽」、抽取阶段又被判「可跳」，要素照样丢）。
     */
    public ExtractPageResult extractPage(String filePath, String keyList, String customElementsJson,
                                         Integer currentPage, Integer totalPages,
                                         String previousExtractionsJson, boolean forceExtract) {
        return extractUpload(filePath, keyList, customElementsJson, currentPage, totalPages,
                previousExtractionsJson, true, forceExtract);
    }

    /**
     * 异步提交整份文档（PDF / 多页 TIFF / OFD）：AIMP 立即返回 task_id，
     * 调用方通过 {@link #getTaskStatus(String)} 轮询页级进度，完成后取回结果，
     * 避免同步等待在大页数文档上触发读取超时。
     */
    public ExtractPageResult submitAsync(String filePath, String keyList, String customElementsJson) {
        return extractUpload(filePath, keyList, customElementsJson, null, null, null, false, false);
    }

    private ExtractPageResult extractUpload(String filePath, String keyList, String customElementsJson,
                                            Integer currentPage, Integer totalPages, String previousExtractionsJson,
                                            boolean sync, boolean forceExtract) {
        // 进程内授权门：所有同步/异步抽取入口都汇聚到这里（直调引擎亦不可绕过）
        LicenseGate.fromSystemProperties().require(ModuleNames.INFO_EXTRACTION);

        ExtractPageResult result = new ExtractPageResult();
        try {
            File file = new File(filePath);
            if (!file.exists()) {
                result.error = "File not found: " + filePath;
                return result;
            }
            byte[] fileBytes = Files.readAllBytes(file.toPath());
            String fileName = file.getName();

            Multipart multipart = Multipart.webKitBoundary()
                    .file(AimpFields.FILE, fileName, fileBytes)
                    .field(AimpFields.KEY_LIST, keyList)
                    .field(AimpFields.SYNC, sync ? "true" : "false");

            if (customElementsJson != null && !customElementsJson.isEmpty()) {
                multipart.field(AimpFields.CUSTOM_ELEMENTS, customElementsJson);
            }

            boolean hasPrev = previousExtractionsJson != null && !previousExtractionsJson.isEmpty();
            boolean hasArchiveCategory = archiveCategory != null && !archiveCategory.isEmpty();
            boolean hasArchiveSubCategory = archiveSubCategory != null && !archiveSubCategory.isEmpty();
            // 反馈上下文：AIMP 据此把本页各字段的原文片段回传 RCP（缺项目/卷号则不传）
            boolean hasFeedback = feedbackProjectId != null && !feedbackProjectId.isEmpty()
                    && feedbackVolumeId != null && !feedbackVolumeId.isEmpty();
            if (currentPage != null || totalPages != null || disableCache || hasPrev
                    || hasArchiveCategory || hasArchiveSubCategory || forceExtract || hasFeedback
                    || fourLevelSplit) {
                ObjectNode opts = mapper.createObjectNode();
                if (currentPage != null) opts.put(AimpFields.CURRENT_PAGE, currentPage);
                if (totalPages != null) opts.put(AimpFields.TOTAL_PAGES, totalPages);
                // 本页是否首页：Grounding 引擎的题名/日期只在首页提取，缺省会被当作续页而丢弃
                if (currentPage != null) opts.put("is_first_page", pageIndependent || currentPage == 1);
                if (disableCache) opts.put(AimpFields.DISABLE_CACHE, true);
                if (forceExtract) opts.put(AimpFields.FORCE_EXTRACT, true);
                if (fourLevelSplit) opts.put("four_level_split", true);
                if (hasArchiveCategory) opts.put(AimpFields.ARCHIVE_CATEGORY, archiveCategory);
                if (hasArchiveSubCategory) opts.put(AimpFields.ARCHIVE_SUB_CATEGORY, archiveSubCategory);
                if (hasPrev) {
                    try {
                        opts.set(AimpFields.PREVIOUS_EXTRACTIONS, mapper.readTree(previousExtractionsJson));
                    } catch (Exception e) {
                        logger.warn("previous_extractions 不是合法JSON，已忽略: " + e.getMessage());
                    }
                }
                if (hasFeedback) {
                    // 键名 "feedback" 为 AIMP 约定的 options 子对象（见 excerpt_uploader 模块注释）；
                    // 页号由 options.current_page + pageOffset 换算成卷内绝对页序
                    ObjectNode fb = opts.putObject("feedback");
                    fb.put("projectId", feedbackProjectId);
                    fb.put("volumeId", feedbackVolumeId);
                    if (feedbackPageOffset > 0) fb.put("pageOffset", feedbackPageOffset);
                    Map<String, String> names = feedbackFieldNames;
                    if (names != null && !names.isEmpty()) {
                        ObjectNode nameNode = fb.putObject("fieldNames");
                        names.forEach(nameNode::put);
                    }
                }
                multipart.field(AimpFields.OPTIONS, opts.toString());
            }

            AimpTransport.Response response = transport.execute(AimpTransport.Request.post(
                    AimpEndpoints.EXTRACT_UPLOAD, multipart.contentType(), multipart.bytes(),
                    CONNECT_TIMEOUT, READ_TIMEOUT));
            if (response.status() == 200) {
                JsonNode json = mapper.readTree(response.text());
                JsonNode taskIdNode = json.get(AimpFields.TASK_ID);
                if (taskIdNode != null && !taskIdNode.isNull()) result.taskId = taskIdNode.asText();
                if (json.has(AimpFields.RESULTS) && json.get(AimpFields.RESULTS).isObject()) {
                    json.get(AimpFields.RESULTS).fields().forEachRemaining(e ->
                            result.values.put(e.getKey(), e.getValue().asText()));
                }
                JsonNode dataNode = json.get(AimpFields.DATA);
                if (dataNode != null && dataNode.has(AimpFields.RESULTS)
                        && dataNode.get(AimpFields.RESULTS).isObject()) {
                    dataNode.get(AimpFields.RESULTS).fields().forEachRemaining(e -> {
                        JsonNode info = e.getValue();
                        if (info != null && info.isObject()) {
                            // 顶层 results 只含请求的要素；AIMP 在 grounding 链路自动追加的
                            // doc_type（页级文种）在顶层可能是空串、只在 data.results 有值。
                            // 不补进 values，分件请求的 pages[].docType 就恒为空，件名只能
                            // 退回纸面题名（BJ01 结婚证内页首行「持证人」被当成件名与四级题名）。
                            // 口径：data 的非空值可覆盖顶层的空值；顶层非空值不被覆盖。
                            String key = e.getKey();
                            String value = info.path("value").asText("");
                            if (!value.trim().isEmpty()) {
                                String existing = result.values.get(key);
                                if (existing == null || existing.trim().isEmpty()) {
                                    result.values.put(key, value);
                                }
                            }
                        }
                        if (info != null && info.isObject() && info.has(AimpFields.CONFIDENCE)) {
                            result.confidences.put(e.getKey(),
                                    info.get(AimpFields.CONFIDENCE).asDouble(0.0));
                        }
                        // 抽取质量（可选）：只增字段，旧 AIMP 不返回时保持 null
                        Double score = qualityScoreOf(info);
                        if (score != null) result.qualityScores.put(e.getKey(), score);
                        List<String> flags = qualityFlagsOf(info);
                        if (flags != null) result.qualityFlags.put(e.getKey(), flags);
                        JsonNode features = qualityFeaturesOf(info);
                        if (features != null) result.qualityFeatures.put(e.getKey(), features);
                    });
                }
                if (result.values.isEmpty() && json.has(AimpFields.EXTRACTED_FIELDS)
                        && json.get(AimpFields.EXTRACTED_FIELDS).isObject()) {
                    json.get(AimpFields.EXTRACTED_FIELDS).fields().forEachRemaining(e ->
                            result.values.put(e.getKey(), e.getValue().asText()));
                }
                JsonNode pc = json.get(AimpFields.PAGE_COUNT);
                if (pc != null && pc.isNumber()) result.pageCount = pc.asInt(1);
                // 同步逐页路径（图片模式）同样要认「本页是否走了 LLM」与页型：
                // 前者供调用方从「平均每页耗时」的摊分里剔除短路页，后者供 pageMap 标注页型。
                // 注意取值位置：同步响应把流水线结果整份放在 data 下（data.processing_mode /
                // data.document_status），只读顶层会恒为空——跳页与页型都拿不到，标记也就画不出来
                JsonNode payload = json.path(AimpFields.DATA);
                if (!payload.isObject() || !payload.has(AimpFields.PROCESSING_MODE)) {
                    payload = json;
                }
                result.skipped = payload.path(AimpFields.PROCESSING_MODE).asText("")
                        .startsWith("single_page_skipped");
                result.pageType = pageTypeOf(payload);
                // 层3 候选页信号：跳过的页会回带 page_status.full_evidence（全文痕迹）与
                // page_status.text_length（OCR 文本长度）。两者随页序收集，分件后交给
                // /extract/piece-integrity 做优先级排序与正则预筛
                JsonNode pageStatus = payload.path("page_status");
                if (pageStatus.isObject()) {
                    JsonNode fullEvidence = pageStatus.path("full_evidence");
                    if (fullEvidence.isArray()) {
                        for (JsonNode n : fullEvidence) result.evidenceHits.add(n.asText(""));
                    }
                    JsonNode textLength = pageStatus.path(AimpFields.TEXT_LENGTH);
                    if (textLength.isNumber()) result.textLength = textLength.asInt();
                }
                // 版面标题块证据（l0.pt 同一次推理）：分件层判件首用，不额外增加推理开销
                JsonNode layoutTitles = payload.path(AimpFields.LAYOUT_TITLES);
                if (layoutTitles.isObject()) {
                    JsonNode trc = layoutTitles.path(AimpFields.TITLE_REGION_COUNT);
                    if (trc.isNumber()) result.titleRegionCount = trc.asInt(0);
                }
                // 证据清单（可选，grounding 专用）：本页若是当事人提交的「证据目录/证据清单」，
                // AIMP 把表体结构化后随页级结果回传，供 OR 融合层定件名与边界。
                // 旧版 AIMP 或 ollama 路线不返回该键，此时保持 null，后续逻辑完全不受影响。
                JsonNode evidenceListNode = payload.path(EVIDENCE_LIST);
                if (evidenceListNode.isObject()) {
                    result.evidenceList = EvidenceList.fromJson(evidenceListNode);
                }
                result.success = true;
            } else {
                result.error = "HTTP " + response.status();
                logger.warn("AIMP extract failed: HTTP " + response.status());
            }
        } catch (Exception e) {
            logger.error("Error extracting: " + filePath, e);
            result.error = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        return result;
    }

    /** 查询异步任务状态（含页级进度）；网络抖动等瞬时错误通过 success=false 返回，由调用方决定是否重试 */
    public TaskStatusResult getTaskStatus(String taskId) {
        TaskStatusResult r = new TaskStatusResult();
        try {
            AimpTransport.Response response = transport.execute(AimpTransport.Request.get(
                    AimpEndpoints.taskStatus(taskId), CONNECT_TIMEOUT, STATUS_READ_TIMEOUT));
            int code = response.status();
            if (code == 200) {
                JsonNode json = mapper.readTree(response.text());
                r.status = json.path(AimpFields.STATUS).asText("");
                r.progress = json.path(AimpFields.PROGRESS).asDouble(0.0);
                r.processedPages = json.path(AimpFields.PROCESSED_PAGES).asInt(0);
                r.totalPages = json.path(AimpFields.TOTAL_PAGES).asInt(0);
                JsonNode errNode = json.get(AimpFields.ERROR);
                if (errNode != null && !errNode.isNull()) r.error = errNode.asText();
                JsonNode resultNode = json.get(AimpFields.RESULT);
                if (resultNode != null && !resultNode.isNull()) r.result = resultNode;
                r.success = true;
            } else {
                r.error = "HTTP " + code;
            }
        } catch (Exception e) {
            logger.warn("Error querying AIMP task status: " + taskId, e);
            r.error = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        return r;
    }

    /**
     * 读取页型：优先 document_status.page_type，缺失时回退 page_status.page_type。
     *
     * <p>实测 AIMP 同步响应里 document_status 常是空对象，真正的页型在 page_status
     * （「signature_page」「content_page」等）。旧逻辑只读前者，页型恒为空，
     * 落款页会被当成新件首页、按 doc_type 变化切件（AH01 起诉状 0004 被切成独立件）。</p>
     */
    static String pageTypeOf(JsonNode payload) {
        if (payload == null) return "";
        String type = payload.path(AimpFields.DOCUMENT_STATUS).path(AimpFields.PAGE_TYPE).asText("");
        if (type.isEmpty()) {
            type = payload.path("page_status").path("page_type").asText("");
        }
        return type;
    }

    /** 把 /task/{taskId} 返回的 result 解析为提取结果（结构与同步响应中的 results 一致） */
    public ExtractPageResult parseTaskResult(JsonNode result) {
        ExtractPageResult r = new ExtractPageResult();
        if (result == null || !result.has("results") || !result.get("results").isObject()) {
            r.error = "任务结果为空";
            return r;
        }
        result.get("results").fields().forEachRemaining(e -> {
            JsonNode info = e.getValue();
            if (info != null && info.isObject()) {
                r.values.put(e.getKey(), info.path("value").asText(""));
                if (info.has("confidence") && !info.get("confidence").isNull()) {
                    r.confidences.put(e.getKey(), info.get("confidence").asDouble(0.0));
                }
                Double score = qualityScoreOf(info);
                if (score != null) r.qualityScores.put(e.getKey(), score);
                List<String> flags = qualityFlagsOf(info);
                if (flags != null) r.qualityFlags.put(e.getKey(), flags);
                JsonNode features = qualityFeaturesOf(info);
                if (features != null) r.qualityFeatures.put(e.getKey(), features);
            } else if (info != null) {
                r.values.put(e.getKey(), info.asText(""));
            }
        });
        parsePageExtractions(result, r);
        // 分类器判定跳过、OCR 文本过短的页：AIMP 在 processing_mode 里标出（single_page_skipped*），
        // 本页并未消耗推理。计入 skipped 供调用方从「平均每页耗时」的摊分里排除
        String mode = result.path("processing_mode").asText("");
        r.skipped = mode.startsWith("single_page_skipped");
        // 全文档累计文本长度（多页流程回带）：为 0 表示逐页都没取到文本（文字层读取失败等
        // 环境异常）。调用方据此跳过缓存写入，避免把一次空结果固化成后续每次都命中的缓存
        JsonNode totalText = result.path("text_length");
        if (totalText.isNumber()) {
            r.textLength = totalText.asInt();
        }
        r.success = true;
        return r;
    }

    /**
     * 解析多页任务结果中的页级明细（page_extractions），
     * 每页形如 {"page_index":3,"elements":{"responsible_party":{"value":"...","confidence":0.9}}}，
     * 转成「要素 → 候选页列表」，供前端点击单元格时定位到取值所在页。
     */
    private void parsePageExtractions(JsonNode result, ExtractPageResult r) {
        JsonNode pages = result.get("page_extractions");
        if (pages == null || !pages.isArray()) return;
        for (JsonNode pageNode : pages) {
            int page = pageNode.path("page_index").asInt(0);
            JsonNode elements = pageNode.get("elements");
            if (page <= 0 || elements == null || !elements.isObject()) continue;
            elements.fields().forEachRemaining(e -> {
                JsonNode info = e.getValue();
                if (info == null || !info.isObject()) return;
                String value = info.path("value").asText("");
                if (value.trim().isEmpty()) return;
                Double confidence = info.has("confidence") && !info.get("confidence").isNull()
                        ? info.get("confidence").asDouble(0.0) : null;
                ElementCandidate cand = new ElementCandidate(value.trim(), confidence, page, null,
                        qualityScoreOf(info), qualityFlagsOf(info), null);
                // 页内结构特征（可选）：随候选一起回传，供反馈样本免于用片段反算
                cand.qualityFeatures = qualityFeaturesOf(info);
                r.candidates.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(cand);
            });
        }
    }

    /**
     * 解析抽取质量分（可选字段，0~1）。缺失、null、非数值都返回 null，绝不抛异常。
     */
    private static Double qualityScoreOf(JsonNode info) {
        if (info == null || !info.isObject()) return null;
        JsonNode node = info.get(AimpFields.QUALITY_SCORE);
        if (node == null || node.isNull()) return null;
        if (node.isNumber()) return node.asDouble();
        try {
            return Double.parseDouble(node.asText().trim());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 解析页内结构特征（可选字段，fv1 对象）。缺失、null、非对象、空对象都返回 null；
     * 返回 {@code deepCopy}，避免调用方持有响应树的引用。
     */
    private static JsonNode qualityFeaturesOf(JsonNode info) {
        if (info == null || !info.isObject()) return null;
        JsonNode node = info.get(QUALITY_FEATURES);
        if (node == null || node.isNull() || !node.isObject() || node.size() == 0) return null;
        return node.deepCopy();
    }

    /** 解析抽取质量原因标记（可选字段）；缺失、null、非数组、空数组都返回 null。 */
    private static List<String> qualityFlagsOf(JsonNode info) {
        if (info == null || !info.isObject()) return null;
        JsonNode node = info.get(AimpFields.QUALITY_FLAGS);
        if (node == null || node.isNull() || !node.isArray()) return null;
        List<String> flags = new ArrayList<>();
        for (JsonNode n : node) {
            String s = n.asText("");
            if (!s.isEmpty()) flags.add(s);
        }
        return flags.isEmpty() ? null : flags;
    }

    public LlmAnalyzeResult llmAnalyze(String prompt, String responseFormat) {
        LicenseGate.fromSystemProperties().require(ModuleNames.AIMP_CHAT);

        LlmAnalyzeResult r = new LlmAnalyzeResult();
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put(AimpFields.PROMPT, prompt);
            body.put(AimpFields.RESPONSE_FORMAT, responseFormat != null ? responseFormat : "json");
            AimpTransport.Response response = transport.execute(AimpTransport.Request.postJson(
                    AimpEndpoints.LLM_ANALYZE, body.toString(), "application/json; charset=UTF-8",
                    CONNECT_TIMEOUT, READ_TIMEOUT));
            if (response.status() == 200) {
                JsonNode json = mapper.readTree(response.text());
                r.success = json.path(AimpFields.SUCCESS).asBoolean(false);
                if (json.has(AimpFields.RESULT)) r.result = json.get(AimpFields.RESULT);
                if (json.has(AimpFields.ERROR)) r.error = json.get(AimpFields.ERROR).asText();
            } else {
                r.success = false;
                r.error = "HTTP " + response.status();
            }
        } catch (Exception e) {
            logger.error("Error calling LLM analyze", e);
            r.success = false;
            r.error = e.getMessage();
        }
        return r;
    }

    /**
     * 卷级二次分件：整卷页级提取完成后调用一次，由 AIMP 用一次 LLM 判断「每一件的起始页」，
     * 区间由服务端按"下一件的起始页 - 1"聚合。
     *
     * <p>页级提取只回答"这一页是什么"，回答不了"这几页是否属于同一件"——后者是卷级语义任务，
     * 字符串相似度无能为力。调用失败或服务端结构校验不过时，调用方回退 {@link TitleSplitter}。
     *
     * @param pageTitles 逐页题名，下标 0 为卷内第 1 页
     */
    public SplitResult splitVolumePieces(List<String> pageTitles, String archiveCategory,
                                         String archiveSubCategory) {
        return splitVolumePieces(pageTitles, null, null, archiveCategory, archiveSubCategory);
    }

    /**
     * 卷级二次分件（带当事人信息）。
     *
     * @param pageParties 逐页当事人（责任者），下标 0 为卷内第 1 页；身份证明类件靠它区分原/被告
     * @param partyRoles  卷宗封面页抽到的原、被告名单（JSON 字符串），整卷一份，与页序无关
     */
    public SplitResult splitVolumePieces(List<String> pageTitles, List<String> pageParties,
                                         String partyRoles, String archiveCategory,
                                         String archiveSubCategory) {
        return splitVolumePieces(pageTitles, pageParties, partyRoles, archiveCategory,
                archiveSubCategory, null, false);
    }

    /**
     * 页级信号：件内四级细分判「新材料首页」用。全部可选，缺省即不参与判定
     * （titleConfidence 为页级题名置信度，titleRegions 为 l0.pt 版面标题块数）。
     */
    public static final class PageSignal {
        public Double titleConfidence;
        public Integer titleRegions;
        public Boolean skipped;
        public String pageType;
        /** 对象：法院文书的相对人（受送达人/受传唤人/被询问人/被执行人…），分件金标准第三项 */
        public String object;
        /**
         * 页级文种（grounding 引擎的规则派生结果，如「居民身份证」）。
         * ollama 引擎的页级结果没有该字段，恒为 null——不写进请求体，请求与改造前一致。
         */
        public String docType;
    }

    /**
     * 卷级二次分件（带当事人信息与件内四级细分开关）。
     *
     * @param pageSignals    逐页信号，下标 0 为卷内第 1 页；null 表示不传（旧行为）
     * @param fourLevelSplit true 时由 AIMP 在主分件之后按 (文种, 责任者) 再切件内材料；
     *                       false 时服务端行为与改造前逐字节一致
     */
    public SplitResult splitVolumePieces(List<String> pageTitles, List<String> pageParties,
                                         String partyRoles, String archiveCategory,
                                         String archiveSubCategory,
                                         List<PageSignal> pageSignals, boolean fourLevelSplit) {
        return splitVolumePieces(pageTitles, pageParties, partyRoles, archiveCategory,
                archiveSubCategory, pageSignals, fourLevelSplit, null);
    }

    /**
     * 带既定件边界的重载。
     *
     * <p>{@code givenPieces} 非空时服务端跳过卷级 LLM 分件，只用这批边界做规则后处理
     * （题名规范化 + 三级材料类别归桶）。规则分件（splitMode=rule/hybrid）后用它补齐
     * ollama 分支本来就有的两项产物——grounding 引擎不提供卷级分件，不走这条路，
     * 这两项在后处理里就一直是空的。
     */
    public SplitResult splitVolumePieces(List<String> pageTitles, List<String> pageParties,
                                         String partyRoles, String archiveCategory,
                                         String archiveSubCategory,
                                         List<PageSignal> pageSignals, boolean fourLevelSplit,
                                         List<TitleSplitter.Piece> givenPieces) {
        LicenseGate.fromSystemProperties().require(ModuleNames.INFO_EXTRACTION);

        SplitResult r = new SplitResult();
        try {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode pages = body.putArray(AimpFields.PAGES);
            for (int i = 0; i < pageTitles.size(); i++) {
                ObjectNode p = pages.addObject();
                p.put(AimpFields.PAGE, i + 1);
                p.put(AimpFields.TITLE, pageTitles.get(i) == null ? "" : pageTitles.get(i));
                if (pageParties != null && i < pageParties.size() && pageParties.get(i) != null) {
                    p.put(AimpFields.PARTY, pageParties.get(i));
                }
                if (pageSignals != null && i < pageSignals.size() && pageSignals.get(i) != null) {
                    PageSignal signal = pageSignals.get(i);
                    if (signal.object != null && !signal.object.trim().isEmpty()) {
                        p.put("object", signal.object.trim());
                    }
                    // 文种：只有 grounding 引擎的页级结果才有；为 null/空时不写键，
                    // 保证 ollama 链路的请求体逐字节不变
                    if (signal.docType != null && !signal.docType.trim().isEmpty()) {
                        p.put("doc_type", signal.docType.trim());
                    }
                    if (signal.titleConfidence != null) {
                        p.put("title_confidence", signal.titleConfidence);
                    }
                    if (signal.titleRegions != null) {
                        p.put("title_regions", signal.titleRegions);
                    }
                    if (signal.skipped != null) {
                        p.put("skipped", signal.skipped);
                    }
                    if (signal.pageType != null) {
                        p.put("page_type", signal.pageType);
                    }
                }
            }
            body.put(AimpFields.TOTAL_PAGES, pageTitles.size());
            if (partyRoles != null && !partyRoles.isEmpty()) body.put(AimpFields.PARTY_ROLES, partyRoles);
            if (archiveCategory != null) body.put(AimpFields.ARCHIVE_CATEGORY, archiveCategory);
            if (archiveSubCategory != null) body.put(AimpFields.ARCHIVE_SUB_CATEGORY, archiveSubCategory);
            if (fourLevelSplit) body.put("four_level_split", true);
            if (givenPieces != null && !givenPieces.isEmpty()) {
                ArrayNode givenNode = body.putArray("pieces");
                for (TitleSplitter.Piece p : givenPieces) {
                    if (p == null || p.startPage <= 0) continue;
                    ObjectNode pn = givenNode.addObject();
                    pn.put(AimpFields.START, p.startPage);
                    pn.put(AimpFields.TITLE, p.title == null ? "" : p.title);
                }
            }

            AimpTransport.Response response = transport.execute(AimpTransport.Request.postJson(
                    AimpEndpoints.EXTRACT_SPLIT_PIECES, body.toString(), "application/json; charset=UTF-8",
                    CONNECT_TIMEOUT, SPLIT_READ_TIMEOUT));
            if (response.status() == 200) {
                JsonNode json = mapper.readTree(response.text());
                r.success = json.path(AimpFields.SUCCESS).asBoolean(false);
                r.reason = json.path(AimpFields.REASON).asText("");
                JsonNode arr = json.path(AimpFields.PIECES);
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        TitleSplitter.Piece p = new TitleSplitter.Piece();
                        p.startPage = n.path(AimpFields.START).asInt(0);
                        p.endPage = n.path(AimpFields.END).asInt(0);
                        p.title = n.path(AimpFields.TITLE).asText("");
                        // 四级题名（客户词表 level4_title 映射后的成品名）由 AIMP 分件侧产出，
                        // 题名本身保持纸面；这里一并取回，供结果表「四级题名」列直接消费。
                        p.level4Title = n.path("level4Title").asText("");
                        p.level3Title = n.path("level3Title").asText("");
                        p.level3Source = n.path("level3Source").asText("");
                        r.pieces.add(p);
                    }
                }
                if (!r.success) r.pieces.clear();
            } else {
                r.success = false;
                r.reason = "HTTP " + response.status();
            }
        } catch (Exception e) {
            logger.error("Error calling volume piece split", e);
            r.success = false;
            r.reason = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        return r;
    }

    /** 卷级分件结果：pieces 为按页序的件区间（服务端已做结构校验） */
    public static class SplitResult {
        public boolean success;
        public String reason = "";
        public List<TitleSplitter.Piece> pieces = new ArrayList<>();
    }

    /**
     * 层2 件级完整性校验：把分件边界与逐页状态交给服务端体检，取回可疑件与建议回抽的页。
     *
     * <p>服务端只做纯计算（不调模型、不读图片），失败或不可用时 success=false——调用方直接
     * 跳过层3 即可，不影响正常出结果。
     *
     * @param pieces         分件结果（件区间 + 件名）
     * @param pageSkipped    逐页「是否被判跳过 LLM」，下标 0 为卷内第 1 页
     * @param pageElements   逐页抽到的要素，下标对齐 pageSkipped；元素可为 null
     * @param requiredElements 必需要素 key 清单；null 或空则取服务端配置（默认仅题名必需）
     * @param maxRetryPages  每件最多回抽页数；null 取服务端配置
     */
    public PieceIntegrityResult pieceIntegrity(List<TitleSplitter.Piece> pieces,
                                              List<Boolean> pageSkipped,
                                              List<Map<String, String>> pageElements,
                                              List<String> requiredElements,
                                              Integer maxRetryPages) {
        return pieceIntegrity(pieces, pageSkipped, pageElements, null, null,
                requiredElements, maxRetryPages);
    }

    /**
     * 层3 完整版重载：额外回传逐页的全文要素痕迹与 OCR 文本长度，服务端据此给回抽候选页
     * 做优先级排序并正则预筛（无这两个信号时服务端回落「件尾优先」简化版）。
     *
     * @param pageEvidence    逐页全文要素痕迹命中，下标对齐 pageSkipped；可为 null
     * @param pageTextLengths 逐页 OCR 文本长度，下标对齐 pageSkipped；可为 null
     */
    public PieceIntegrityResult pieceIntegrity(List<TitleSplitter.Piece> pieces,
                                              List<Boolean> pageSkipped,
                                              List<Map<String, String>> pageElements,
                                              List<List<String>> pageEvidence,
                                              List<Integer> pageTextLengths,
                                              List<String> requiredElements,
                                              Integer maxRetryPages) {
        LicenseGate.fromSystemProperties().require(ModuleNames.INFO_EXTRACTION);

        PieceIntegrityResult r = new PieceIntegrityResult();
        try {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode pieceArr = body.putArray(AimpFields.PIECES);
            for (TitleSplitter.Piece p : pieces) {
                ObjectNode n = pieceArr.addObject();
                n.put(AimpFields.START, p.startPage);
                n.put(AimpFields.END, p.endPage);
                n.put(AimpFields.TITLE, p.title == null ? "" : p.title);
            }
            ArrayNode pageArr = body.putArray(AimpFields.PAGES);
            int pageTotal = pageSkipped == null ? 0 : pageSkipped.size();
            for (int i = 0; i < pageTotal; i++) {
                ObjectNode n = pageArr.addObject();
                n.put(AimpFields.PAGE, i + 1);
                n.put(AimpFields.SKIPPED, Boolean.TRUE.equals(pageSkipped.get(i)));
                ObjectNode els = n.putObject(AimpFields.ELEMENTS);
                Map<String, String> vals = pageElements != null && i < pageElements.size()
                        ? pageElements.get(i) : null;
                if (vals != null) {
                    for (Map.Entry<String, String> e : vals.entrySet()) {
                        if (e.getValue() != null && !e.getValue().trim().isEmpty()) {
                            els.put(e.getKey(), e.getValue());
                        }
                    }
                }
                // 层3 完整版候选页信号：有痕迹才带 evidence（无痕迹页不带，服务端视作无信号页），
                // text_length 有回传就带——服务端靠它做正则预筛（剔除文本过短的页）
                List<String> evidence = pageEvidence != null && i < pageEvidence.size()
                        ? pageEvidence.get(i) : null;
                if (evidence != null && !evidence.isEmpty()) {
                    ArrayNode evArr = n.putArray(AimpFields.EVIDENCE);
                    for (String h : evidence) {
                        if (h != null && !h.trim().isEmpty()) evArr.add(h);
                    }
                }
                if (pageTextLengths != null && i < pageTextLengths.size()
                        && pageTextLengths.get(i) != null) {
                    n.put(AimpFields.TEXT_LENGTH, pageTextLengths.get(i));
                }
            }
            if (requiredElements != null && !requiredElements.isEmpty()) {
                ArrayNode req = body.putArray(AimpFields.REQUIRED_ELEMENTS);
                for (String k : requiredElements) req.add(k);
            }
            if (maxRetryPages != null) body.put(AimpFields.MAX_RETRY_PAGES, maxRetryPages);

            AimpTransport.Response response = transport.execute(AimpTransport.Request.postJson(
                    AimpEndpoints.EXTRACT_PIECE_INTEGRITY, body.toString(), "application/json; charset=UTF-8",
                    CONNECT_TIMEOUT, READ_TIMEOUT));
            if (response.status() == 200) {
                JsonNode json = mapper.readTree(response.text());
                r.success = json.path(AimpFields.SUCCESS).asBoolean(false);
                r.reason = json.path(AimpFields.REASON).asText("");
                JsonNode summary = json.path(AimpFields.SUMMARY);
                r.suspectPieces = summary.path(AimpFields.SUSPECT_PIECES).asInt(0);
                r.retryPageCount = summary.path(AimpFields.RETRY_PAGES).asInt(0);
                for (JsonNode n : json.path(AimpFields.DASHBOARD)) {
                    PieceIntegrityItem item = new PieceIntegrityItem();
                    item.index = n.path(AimpFields.INDEX).asInt(0);
                    item.start = n.path(AimpFields.START).asInt(0);
                    item.end = n.path(AimpFields.END).asInt(0);
                    item.title = n.path(AimpFields.TITLE).asText("");
                    item.suspect = n.path(AimpFields.SUSPECT).asBoolean(false);
                    for (JsonNode m : n.path(AimpFields.MISSING)) item.missing.add(m.asText(""));
                    for (JsonNode pg : n.path(AimpFields.RETRY_PAGES)) item.retryPages.add(pg.asInt(0));
                    r.dashboard.add(item);
                }
                if (!r.success) r.dashboard.clear();
            } else {
                r.success = false;
                r.reason = "HTTP " + response.status();
            }
        } catch (Exception e) {
            logger.warn("Error calling piece integrity", e);
            r.success = false;
            r.reason = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        return r;
    }

    /** 单件体检结论：缺哪些要素、建议回抽哪些页 */
    public static class PieceIntegrityItem {
        public int index;
        public int start;
        public int end;
        public String title = "";
        public List<String> missing = new ArrayList<>();
        public List<Integer> retryPages = new ArrayList<>();
        public boolean suspect;
    }

    /** 件级完整性校验结果：dashboard 逐件一条，统计值来自服务端 summary */
    public static class PieceIntegrityResult {
        public boolean success;
        public String reason = "";
        public List<PieceIntegrityItem> dashboard = new ArrayList<>();
        public int suspectPieces;
        public int retryPageCount;
    }

    public static class LlmAnalyzeResult {
        public boolean success;
        public JsonNode result;
        public String error;
        public boolean isSuccess() { return success; }
        public void setSuccess(boolean s) { this.success = s; }
        public JsonNode getResult() { return result; }
        public void setResult(JsonNode r) { this.result = r; }
        public String getError() { return error; }
        public void setError(String e) { this.error = e; }
    }

    public static class ExtractPageResult {
        public boolean success;
        public int pageCount = 1;
        /**
         * 本页未走 LLM：分类器判定跳过，或 OCR 文本过短直接短路。
         * 这类页毫秒级返回，统计「平均每页耗时」时不能按它计数，否则连续跳过的批会把平均值
         * 拉得远小于真实推理速度，前端揭示节奏随之忽快忽慢。
         */
        public boolean skipped;
        /**
         * 本页页型（AIMP 六分类之一：header_page/content_page/signature_page/tail_page/
         * table_content_page/attachment_page）。分类器未启用或模型没给出时为空串。
         */
        public String pageType = "";
        /**
         * 层3 回抽的候选页信号（AIMP 逐页响应的 page_status.full_evidence）：本页**全文口径**
         * 的要素痕迹命中类别。层1 的位置化判据对本页无命中才会跳过，但全文里往往仍有痕迹，
         * 层3 据此给回抽候选页排序。非跳过页或分类器未启用时为空列表。
         */
        public List<String> evidenceHits = new ArrayList<>();
        /**
         * 层3 正则预筛用：本页 OCR 文本长度（AIMP page_status.text_length）。AIMP 未回传时为
         * null，此时服务端不做预筛，保持与简化版一致的候选池。
         */
        public Integer textLength;
        /**
         * 版面分析模型（l0.pt，与印章检测共用同一次推理）在本页检出的「标题」类块数量。
         * 分件层判定「件首」的强证据：题名非空且置信度达标、同时本页存在版面标题块，
         * 才认作新件起点。印章处理未启用、模型不可用或本页未检出标题块时为 0。
         */
        public int titleRegionCount;
        /** 异步提交时 AIMP 返回的任务号 */
        public String taskId;
        public Map<String, String> values = new HashMap<>();
        public Map<String, Double> confidences = new LinkedHashMap<>();
        /** 各要素的抽取质量分（可选，0~1）；AIMP 未开启质量校验或旧版本时不写入 */
        public Map<String, Double> qualityScores = new LinkedHashMap<>();
        /** 各要素的质量原因标记（可选）；空数组/缺失均不写入 */
        public Map<String, List<String>> qualityFlags = new LinkedHashMap<>();
        /** 各要素的页内结构特征（可选，fv1）；AIMP 未开启质量校验或旧版本时不写入 */
        public Map<String, JsonNode> qualityFeatures = new LinkedHashMap<>();
        /** 页级候选：要素 key → 该要素在各页出现的取值与置信度（多页任务才有） */
        public Map<String, List<ElementCandidate>> candidates = new LinkedHashMap<>();
        /**
         * 本页的证据清单解析结果（可选，grounding 专用）：本页不是「证据目录/证据清单」、
         * 旧版 AIMP 或 ollama 路线时均为 null。由分件融合层消费，不落盘。
         */
        public EvidenceList evidenceList;
        public String error;
    }

    /** 证据清单页的结构化结果（AIMP {@code evidence_list} 的镜像，字段一一对应） */
    public static class EvidenceList {
        /** 是否判定为清单页（解析失败/非清单时为 false，此时 rows 为空） */
        public boolean isList;
        /** 清单页标题（取页面上的「证据目录/证据清单」等词）；取不到时为空串 */
        public String title = "";
        /** 清单提交人方别（AIMP 从「提交人：原告/被告」栏解析）；认不出为空串 */
        public String party = "";
        /** 清单表体逐行；顺序即纸面阅读顺序 */
        public List<EvidenceRow> rows = new ArrayList<>();
        /** 表头识别置信度（0~1） */
        public double headerConfidence;
        /** 整页解析置信度（0~1） */
        public double parseConfidence;
        /** 清单页自身的四级题名（AIMP 按客户词表映射，如「证据清单」）；缺失为空串 */
        public String level4Title = "";
        /** 清单页自身的材料类别（如「原告举证材料」）；缺失为空串 */
        public String level3Title = "";
        /**
         * 清单是否可信（AIMP 判定：行数足够且表头含「名称+页数」）。
         * 旧版 AIMP 不返回该字段时按 true 处理，保持既有行为。
         */
        public boolean trusted = true;

        /** 容错解析：任何字段缺失/类型不符都退化为缺省值，绝不抛异常。 */
        public static EvidenceList fromJson(JsonNode node) {
            EvidenceList list = new EvidenceList();
            if (node == null || !node.isObject()) return list;
            list.isList = node.path("is_list").asBoolean(false);
            list.title = node.path("title").asText("");
            list.party = node.path("party").asText("");
            list.headerConfidence = node.path("header_confidence").asDouble(0.0);
            list.parseConfidence = node.path("parse_confidence").asDouble(0.0);
            list.level4Title = node.path("level4Title").asText("");
            list.level3Title = node.path("level3Title").asText("");
            // 旧版 AIMP 无 trusted 字段：缺省视为可信，避免升级前证据清单整体失效
            list.trusted = !node.has("trusted") || node.path("trusted").asBoolean(false);
            JsonNode rowsNode = node.path("rows");
            if (rowsNode.isArray()) {
                for (JsonNode rowNode : rowsNode) {
                    if (rowNode == null || !rowNode.isObject()) continue;
                    EvidenceRow row = new EvidenceRow();
                    row.seq = rowNode.path("seq").asInt(0);
                    row.nameRaw = rowNode.path("name_raw").asText("");
                    row.pagesText = rowNode.path("pages_text").asText("");
                    row.pageCount = rowNode.hasNonNull("page_count") && rowNode.get("page_count").isNumber()
                            ? rowNode.get("page_count").asInt() : null;
                    row.source = rowNode.path("source").asText("");
                    row.purpose = rowNode.path("purpose").asText("");
                    row.level4Title = rowNode.path("level4Title").asText("");
                    row.level3Title = rowNode.path("level3Title").asText("");
                    list.rows.add(row);
                }
            }
            return list;
        }
    }

    /** 证据清单的一行（一份证据） */
    public static class EvidenceRow {
        /** 序号（纸面编号，缺失/非数字为 0） */
        public int seq;
        /** 证据名称原文（未清洗；清洗属于 OR 融合层职责） */
        public String nameRaw = "";
        /** 页数/页码原文（未解析） */
        public String pagesText = "";
        /** 解析出的页数；解析不出为 null */
        public Integer pageCount;
        /** 来源列 */
        public String source = "";
        /** 证明对象/内容列 */
        public String purpose = "";
        /** 四级题名（AIMP 按客户 l1-catalog 映射的证据名称规范名）；缺失为空串 */
        public String level4Title = "";
        /** 材料类别（AIMP 映射的三级材料类别）；缺失为空串 */
        public String level3Title = "";
    }

    /** 某要素在某一页上的取值（page 为该文件/文件夹内的 1 起页序） */
    public static class ElementCandidate {
        public final String value;
        public final Double confidence;
        public final int page;
        /** 整目录成件的图片批次：该页对应的文件名，前端据此定位而不依赖目录列举顺序 */
        public String fileName;
        /** 该页抽取质量分（可选，0~1）；AIMP 未评分或旧版本时为 null */
        public final Double qualityScore;
        /** 该页质量原因标记（可选）；无标记时为 null */
        public final List<String> qualityFlags;
        /** 该页的页内结构特征（可选，fv1）；旧 AIMP 或未开启质量校验时为 null */
        public JsonNode qualityFeatures;
        /**
         * 胜出标记：该候选就是最终写入单元格的取值来源。由 Java 在写行时确定，
         * 前端据此取质量而不做文本比对。默认 null（未标记）。
         */
        public Boolean winner;

        public ElementCandidate(String value, Double confidence, int page) {
            this(value, confidence, page, null, null, null, null);
        }

        public ElementCandidate(String value, Double confidence, int page, String fileName) {
            this(value, confidence, page, fileName, null, null, null);
        }

        public ElementCandidate(String value, Double confidence, int page, String fileName,
                                Double qualityScore, List<String> qualityFlags, Boolean winner) {
            this.value = value;
            this.confidence = confidence;
            this.page = page;
            this.fileName = fileName;
            this.qualityScore = qualityScore;
            this.qualityFlags = qualityFlags;
            this.winner = winner;
        }
    }

    public static class TaskStatusResult {
        public boolean success;
        public String status = "";
        public double progress;
        public int processedPages;
        public int totalPages;
        public String error;
        /** 任务完成时携带的结果（JSON） */
        public JsonNode result;
    }
}

