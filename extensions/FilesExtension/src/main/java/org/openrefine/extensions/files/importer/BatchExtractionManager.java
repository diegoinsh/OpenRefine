package org.openrefine.extensions.files.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.refine.ProjectManager;
import com.google.refine.model.Cell;
import com.google.refine.model.Column;
import com.google.refine.model.ColumnModel;
import com.google.refine.model.ModelException;
import com.google.refine.model.Project;
import com.google.refine.model.Row;
import com.google.refine.model.SheetData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class BatchExtractionManager {

    private static final Logger logger = LoggerFactory.getLogger(BatchExtractionManager.class);
    private static final BatchExtractionManager INSTANCE = new BatchExtractionManager();
    private static final int MAX_CONSECUTIVE_FAILURES = 5;
    /** 要素置信度下限：低于该值的取值视为幻觉（如顶部归档章乱码），不写入结果 */
    private static final double MIN_ELEMENT_CONFIDENCE = 0.3;
    /**
     * 成文日期的件内页位置加分：落款、标题下方的成文日期都靠在文书头尾，正文中部的日期
     * 多是叙述性日期。分值取 0.1，只作微调——档位差（0.95 / 0.5 / 0.15）远比它大，
     * 页位置只在同等档位之间起裁决作用。
     */
    private static final double DATE_EDGE_PAGE_BONUS = 0.1;
    /**
     * 分件层「件首」门限：题名置信度须达到该值，才认作新件起点（与版面标题块证据联合裁定，
     * 见 {@link TitleSplitter#split(List, double, boolean, List, List, double)}）。
     */
    private static final double TITLE_START_CONFIDENCE = TitleSplitter.DEFAULT_TITLE_CONFIDENCE_THRESHOLD;

    /**
     * 件级「身份属性」：题名/文号/责任者的权威载体是**件首页**（标题页）。跨页择优在并列时
     * 按「先出现者胜」取件内最早页的值——正常情形下就是件首页；但分件改写或续页照抄前一页
     * 文号（串页）时，择优可能取到串入的取值。故以件首页实际取值做一次纠正（见
     * {@link #applyPieceStartAuthority}）。
     */
    private static final List<String> PIECE_START_AUTHORITY_KEYS =
            Arrays.asList("title", "document_number", "responsible_party");

    private static final int SAVE_EVERY_ROWS = 10;
    /** 异步任务轮询间隔 */
    private static final int ASYNC_POLL_INTERVAL_MS = 1000;
    /** 单份文档异步提取的等待上限；页数极多时远大于同步读取超时，且可随时取消 */
    private static final long ASYNC_TASK_DEADLINE_MS = 60L * 60 * 1000;
    private static final ObjectMapper mapper = new ObjectMapper();

    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_PAUSED = "paused";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_CANCELLED = "cancelled";
    public static final String STATUS_FAILED = "failed";

    /** 项目 metadata 中「要素取值所在页码」的键，形如 {行号: {列名: [{v:取值, c:置信度, p:页码}]}} */
    public static final String PAGE_MAP_KEY = "aimpElementPageMap";

    /**
     * 卷级要素列清单（项目 metadata）：值为 JSON 数组 {@code [{"key","name"}, ...]}，
     * 只含本模板实际生成列的卷级要素。结果接口据此判断「卷级行上哪些要素列缺值」，
     * 以 {@code missingFields} 随结果返回——随案（在办）卷的卷级要素尚未形成，
     * 需要显式告知调用方「是缺项，不是没抽到」。
     */
    public static final String VOLUME_FIELDS_KEY = "aimpVolumeLevelFields";

    /**
     * 页映射的行级键「件首页」：值为 {v,c,p,f}，p 为件起始页、f 为该页文件名。
     * 前端点击「要素以外的行」时按它定位到该件第一页；与列名区分开，不会与要素候选混淆。
     */
    public static final String PIECE_START_KEY = "__piece_start__";

    /**
     * 「卷级」表在页映射里的键前缀：卷内行用纯行号（如 "3"），卷级行用「表id:行号」（如 "batch#卷级:0"）。
     * 两张表的行号都从 0 起，不加前缀会互相串页；前端按当前活动表决定用哪种键。
     */
    public static final String SUMMARY_PAGE_MAP_PREFIX = BatchExtractionCommand.SUMMARY_SHEET_ID + ":";

    /**
     * 页映射的保留键「页型」：值为 `{卷路径: {页号: page_type}}`。
     *
     * <p>页型是**逐页**信息，而页映射的其余键都是**逐行（逐件）**信息——一件多页，塞进行节点
     * 装不下（只留一个丢信息，塞成数组又破坏 {v,p,f} 的单值结构，前端的定位解析会踩空）。
     * 故按「卷 + 页号」建一层卷级映射：页号只在卷内唯一，卷路径才是「页」的身份。
     *
     * <p>挂在同一份 pageMap metadata 下而非另开 metadata 键：前端拉 pageMap 时免费拿到，
     * 无需新增一次请求；数值型行号键与它以 `__` 前缀天然不冲突。
     */
    public static final String PAGE_TYPE_MAP_KEY = "__page_types__";

    /**
     * 页映射的保留键「逐页清单」：{行号: [{fileName, pageIndex, pageNo?, filePage?}]}。
     *
     * <p>「起止页号」只是展示口径（文件名解析页号优先，解析不到回退列表序号），
     * 不能作为稳定的页身份。这里把每件的真实页清单登记下来：
     * {@code fileName} 为含扩展名的完整文件名（业务身份），{@code pageIndex} 为卷内自然序
     * 1-based 位置（技术定位），{@code pageNo} 为文件名解析出的展示页号（可空），
     * {@code filePage} 为 PDF 文件内页序（仅 PDF 模式有）。下游按页调整时以此为准。</p>
     */
    public static final String PIECE_PAGES_KEY = "__piece_pages__";

    /**
     * 诉讼档案单批并发页数。需与以下两处对齐，否则以最小值生效：
     * Ollama 的 OLLAMA_NUM_PARALLEL、AIMP 的 config/single_gpu_config.yaml 中
     * pipeline.max_workers，当前三者均为 4。
     * 实测（2026-09-26）：本机 GPU 上 OCR 与 LLM 共用带宽，4→8 路时单路 decode
     * 的 ms/token 精确翻倍、页吞吐仅 +3%，而单页耗时从 13.4s 涨到 26-34s，
     * 故维持 4 路。压测中「4→8 有 +16%」是 GPU 上只有 LLM 时的结论，不适用于本机生产。
     */
    private static final int PAGE_CONCURRENCY = 4;

    public static class Task {
        public final long projectId;
        public final String rootPath;
        public final ExtractionTemplate template;
        public final List<CustomElementType> customElements;
        /** 档案门类，决定 AIMP 侧使用的提取规则提示词；null 时由 AIMP 回退文书档案 */
        public final String archiveCategory;
        /** 专业档案的二级细分类别；非空时优先于门类匹配 AIMP 侧规则，未命中则回退门类规则 */
        public final String archiveSubCategory;
        /** 本批次勾选提取的固定要素键；为空表示使用模板的全部要素 */
        public final List<String> selectedKeys;
        public final List<UnitScanner.Volume> units;
        public final boolean disableCache;

        /**
         * 续跑模式：本次不是「从头重跑」，而是接着上次中断处跑——项目里已落盘的卷不重算，
         * 只补跑尚未完成的卷。见 {@link #completedUnits}。
         */
        public final boolean resume;

        /**
         * 已完整跑完并落盘的卷名（含次数前次运行留下的）：续跑时跳过这些卷，直接沿用项目里
         * 已有的卷内/卷级结果，不再重算（卷级分件与层3 回溯没有缓存，重算即重新调用 AIMP）。
         * 每跑完一卷即追加并落盘（{@link #persistCompletedUnits}），进程被强杀也能保住断点。
         */
        public final Set<String> completedUnits;

        public volatile int totalPages;
        /** 待处理件数（每个子文件夹或单个 PDF 文件各算一件，与页数无关） */
        public volatile int totalFiles;
        public volatile int processedFiles;
        public volatile boolean cancelRequested;
        /**
         * 暂停标志：置位后任务在批/页边界原地等待（不中断线程），恢复后从断点继续。
         * 与数据质量任务一致，采用标志位轮询而非线程中断。
         */
        public volatile boolean paused;
        public volatile String status = STATUS_RUNNING;
        public volatile String message = "";
        public volatile int processedPages;
        public volatile int failedPages;
        public volatile String currentUnit = "";
        public volatile int rowsAppended;
        /**
         * 当前件（案卷/件）内的完成度 0..1。
         * 顶部进度条按「已完成件数 + 件内完成度」推进：PDF 实际页数只能在处理中动态探明，
         * 若直接用 processedPages/totalPages，分母会后移造成百分比回退（进度条来回跳动）。
         */
        public volatile double unitFraction;

        /** 已进入的卷序号（从 1 起）：页号只在卷内唯一，前端据此判断预览队列是否该重置 */
        public volatile int volumeIndex;

        /** 批次开始时间（epoch 毫秒）：前端据此计算「已耗时」并按进度推算总耗时 */
        public volatile long startedAt;

        // ── 耗时归因打点（2026-10-03）：整批各阶段累计毫秒数 ──
        // 目的：OR 全链路实测 5.6s/页，而页级提取仅 1.5~2.0s/页，差额去向未知。
        // 在阶段边界记账，批次结束由 logTimingSummary() 打一条 [TIMING] 汇总。
        public volatile long tScanMs;       // 卷扫描（UnitScanner.scanVolumes，start 阶段）
        public volatile long tExecMs;       // executeExtraction 全程（分母，含未打点部分）
        public volatile long tExtractMs;    // 页级提取（AIMP OCR+LLM，含并发等待）
        public volatile long tSplitMs;      // 卷级分件（AIMP LLM 定件）
        public volatile long tBacktrackMs;  // 层3 定向回溯补抽
        public volatile long tMergeMs;      // 件级归并 + 写行 + 页映射（含 appendUnitRow）
        public volatile long tSaveMs;       // 落盘（flushPageMap + ensureProjectSaved）

        /**
         * 页级预览的容量上限：**本卷**保留全部已抽页，换卷时清空。
         *
         * <p>此前只保留最近 40 页，导致重新进入项目页（或续跑）时界面上只剩最近 40 条，
         * 用户看不到本卷已抽过的页。法院案卷单卷 2-300 页很常见，故按「整卷保留 + 上限兜底」
         * 处理：上限只用于防极端长的输入撑爆内存，正常卷次不会触到。
         */
        private static final int MAX_PAGE_PREVIEWS = 2000;
        /**
         * 最近完成的页级识别结果（页号 → 摘要），按页号有序。
         *
         * 件级行要等整卷抽完、分件矫正之后才写入，长卷期间界面会长时间空白；这里把每页
         * 识别到的内容先存下来供前端展示「AI 认出了什么」。**未经件级合并与分件**，只用于
         * 观察进展，不作为结果。进入新卷时清空，始终保持为当前卷的进展。
         */
        public final NavigableMap<Integer, PagePreview> recentPages =
                Collections.synchronizedNavigableMap(new TreeMap<>());

        /** 要素取值所在页码：{行号: {列名: [{v,c,p}]}}，随行写入并定期落到项目 metadata */
        public final ObjectNode pageMap = mapper.createObjectNode();

        /** 案卷级双表项目的「卷内」数据表；文件级单表项目为 null，直接写入 project */
        public SheetData innerSheet;
        /** 案卷级双表项目的「卷级」汇总数据表；文件级单表项目为 null */
        public SheetData summarySheet;
        /** 各案卷的汇总累加状态，按卷的扫描顺序保序 */
        public final Map<String, VolumeSummary> volumeSummaries = new LinkedHashMap<>();

        public Task(long projectId, String rootPath, ExtractionTemplate template,
                    List<CustomElementType> customElements, String archiveCategory,
                    String archiveSubCategory, List<String> selectedKeys,
                    List<UnitScanner.Volume> units, boolean disableCache,
                    boolean resume, List<String> completedUnits) {
            this.projectId = projectId;
            this.rootPath = rootPath;
            this.template = template;
            this.customElements = customElements;
            this.archiveCategory = archiveCategory;
            this.archiveSubCategory = archiveSubCategory;
            this.selectedKeys = selectedKeys;
            this.units = units;
            this.disableCache = disableCache;
            this.resume = resume;
            this.completedUnits = new LinkedHashSet<>(completedUnits == null
                    ? Collections.emptyList() : completedUnits);
            int total = 0;
            for (UnitScanner.Volume u : units) total += u.pages.size();
            this.totalPages = total;
            this.totalFiles = units.size();
        }

        /**
         * 把「已完成的卷」落盘：整卷的行全部写入项目后才登记，故重启续跑时
         * 「项目里已有该卷数据」与「登记表里该卷已完成」两者一致，不会出现只写了一半的卷。
         */
        synchronized void persistCompletedUnits() {
            ExtractionTaskRegistry.updateCompletedUnits(projectId,
                    new ArrayList<>(completedUnits));
        }

        /** 一页的识别摘要：未经件级合并与分件矫正，仅供观察进展，不作为结果 */
        public static final class PagePreview {
            public final int page;
            public final String fileName;
            /** 该页识别到的全部要素（key → 值，已过滤低置信度取值），按要素顺序展示 */
            public final Map<String, String> values;
            /**
             * 本页结果是否来自页级缓存（上次运行已识别过）。
             *
             * <p>续跑时前面若干页是靠缓存复用、毫秒级回收的「历史」，不是「刚发生」；
             * 前端据此把这些页一次性铺在预览里，而不是按新页的平均识别耗时逐条揭示——
             * 否则重启后几十上百页历史会一条条回放，界面永远在追赶进度。
             */
            public final boolean cached;

            PagePreview(int page, String fileName, Map<String, String> values, boolean cached) {
                this.page = page;
                this.fileName = fileName;
                this.values = values;
                this.cached = cached;
            }
        }

        /**
         * 把当前进度落盘：processedPages 每次「页处理完毕」（命中缓存或新识别成功）即递增，
         * 与缓存里已跑完的页数一致。中断（尤其强杀）后内存任务丢失，控制台列表的中断态
         * 就取这里落下的值，从而显示「缓存中已经跑完的页数」，而不是回落到 0。
         */
        synchronized void persistProgress() {
            ExtractionTaskRegistry.updateProgress(projectId, processedPages, totalPages);
        }

        /** 记一页的识别结果；超出容量时丢弃最旧的一页，保证长卷不撑内存 */
        void recordPagePreview(int page, String fileName, Map<String, String> values) {
            recordPagePreview(page, fileName, values, false);
        }

        /**
         * @param cached 本页结果是否复用自页级缓存。续跑时前面的页是历史（毫秒级回收），
         *               前端据此一次性铺开，不按新页的平均识别耗时逐条揭示。
         */
        void recordPagePreview(int page, String fileName, Map<String, String> values, boolean cached) {
            synchronized (recentPages) {
                recentPages.put(page, new PagePreview(page, fileName, values, cached));
                while (recentPages.size() > MAX_PAGE_PREVIEWS) {
                    recentPages.pollFirstEntry();
                }
            }
        }

        /** 进入新卷时清空预览：页号只在卷内唯一，跨卷累积会把不同卷的页混在一起 */
        void clearPagePreviews() {
            synchronized (recentPages) {
                recentPages.clear();
            }
        }

        /**
         * 记一页的页型与「是否被判跳过」到页映射的保留键下
         * （`{卷路径: {页号: {"t": 页型, "s": 是否跳过}}}`）。
         *
         * <p>`s` 是必要的：页型回答不了"这页有没有送过 LLM"——被跳过的页同样有页型（分类器
         * 跳过分支也会回传 `document_status.page_type`），而 `content_page` 也可能是没跳过的页
         * （层1 命中痕迹或 LR 判它是件首）。用户核对空单元格时，需要的是"这页没抽"这个确定答案。
         *
         * <p>页型为空且未跳过（分类器未启用、或模型没给出页型）时什么都不记——宁缺勿造。
         * 每次写入**整体替换**该页节点，故层3 回抽成功后会把 `s` 正确改回 false。
         */
        void recordPageType(String volumePath, int page, String pageType, boolean skipped) {
            boolean hasType = pageType != null && !pageType.isEmpty();
            if (volumePath == null || (!hasType && !skipped)) return;
            synchronized (pageMap) {
                JsonNode typesNode = pageMap.get(PAGE_TYPE_MAP_KEY);
                if (typesNode == null || !typesNode.isObject()) {
                    typesNode = mapper.createObjectNode();
                    pageMap.set(PAGE_TYPE_MAP_KEY, typesNode);
                }
                // 必须先按卷路径建一层：卷内页号只在卷内唯一，两卷各自的第 1 页不能互相覆盖
                ObjectNode volumeNode = ((ObjectNode) typesNode).with(volumePath);
                ObjectNode pageNode = mapper.createObjectNode();
                if (hasType) pageNode.put("t", pageType);
                pageNode.put("s", skipped);
                volumeNode.set(String.valueOf(page), pageNode);
            }
        }

        /** 页级抽取的并发度：1 表示逐页串行调用，大于 1 表示按批并发（前端据此决定揭示节奏） */
        public volatile int pageConcurrency = 1;
        /**
         * 平均每页耗时（毫秒）：并发时按「批耗时 ÷ 批页数」，只取**最近若干批**的滑动平均。
         *
         * 不用任务级累计平均：单页耗时随输出长度在 7~21s 间波动，累计平均对当前速度无感；
         * 且首批含模型预热/首次推理（首次 prefill 明显偏慢），算进去会让卷首的揭示节奏长期偏慢。
         * 故跳过每卷首批、只留最近 {@link #PAGE_TIMING_WINDOW} 批，换卷时重置。
         */
        private static final int PAGE_TIMING_WINDOW = 8;
        private final Object pageTimingLock = new Object();
        /** 最近若干批的 {批墙钟(ms), 批页数}，容量 PAGE_TIMING_WINDOW */
        private final Deque<long[]> pageTiming = new ArrayDeque<>();
        private int pageTimingBatches;

        void recordPageTiming(long millis, int pages) {
            if (millis <= 0 || pages <= 0) return;
            synchronized (pageTimingLock) {
                pageTimingBatches++;
                if (pageTimingBatches == 1) return;   // 首批含预热/首次推理，不代表稳定速度
                pageTiming.addLast(new long[] { millis, pages });
                while (pageTiming.size() > PAGE_TIMING_WINDOW) {
                    pageTiming.pollFirst();
                }
            }
        }

        int avgPageMillis() {
            synchronized (pageTimingLock) {
                long total = 0;
                int count = 0;
                for (long[] batch : pageTiming) {
                    total += batch[0];
                    count += (int) batch[1];
                }
                return count <= 0 ? 0 : (int) (total / count);
            }
        }

        /** 换卷时重置耗时窗口：新卷首批同样含新一轮启动开销，需重新跳过 */
        void resetPageTiming() {
            synchronized (pageTimingLock) {
                pageTiming.clear();
                pageTimingBatches = 0;
            }
        }
    }

    /**
     * 单个案卷的卷级汇总累加状态：卷内每落一行即累加一次，
     * 责任者去重保序，成文日期只取非空并记录最早/最晚，页数与文件份数按实际累加。
     */
    static class VolumeSummary {
        final String caseNo;
        final String folderPath;
        /** 卷内文件份数：按件级条目累加（件数），而非目录下扫描文件个数（含封面/目录/备考表等） */
        int pieceCount;
        final Set<String> responsibleParties = new LinkedHashSet<>();
        /** 卷内各件题名拆出的事由，去重保序 */
        final Set<String> causes = new LinkedHashSet<>();
        /** 卷内各件题名拆出的文种，去重保序 */
        final Set<String> docTypes = new LinkedHashSet<>();
        /** 卷内出现过的法院名及件数：诉讼档案卷级题名要取本卷立卷法院，而非原审法院 */
        final Map<String, Integer> courtCounts = new LinkedHashMap<>();
        /**
         * 卷内各件的题名原文：判定本卷是否已形成结案文书。
         * 随案（在办）卷止于审理阶段锚点，卷内没有判决书/裁定书/调解书/结案登记表，
         * 结案方式也就没有来源；此前从程序性文书上抽到的「判决」「调解」等按无依据处理。
         */
        final List<String> pieceTitles = new ArrayList<>();
        /**
         * 卷级要素汇总结果：key → 取值，写入「卷级」表对应列。
         * 各要素的汇总规则见 add / resolveElements：当事人并集去重、结案方式取最晚一件、
         * 密级与开放状态取最严一档、案由/审级/保管期限取众数。
         */
        final Map<String, String> volumeElements = new LinkedHashMap<>();
        /** 众数类卷级要素的计数：key → 值 → 出现件数 */
        private final Map<String, Map<String, Integer>> elementCounts = new LinkedHashMap<>();
        /** 「取最终结论」类要素（结案方式）：key → 当前最优值所属件的成文日期 */
        private final Map<String, String> elementDates = new LinkedHashMap<>();
        /** 当事人名单：卷内各件当事人拆分、剔除诉讼地位称谓后去重保序 */
        private final Set<String> partyNames = new LinkedHashSet<>();
        /** 当事人出现在多少个件上：低频噪声过滤用 */
        private final Map<String, Integer> partyNameCounts = new LinkedHashMap<>();
        /**
         * 每个当事人名出现在哪些件（件序号集合）：用于区分「错字」与「真实的不同人」。
         * 兄弟姐妹常只差一个字、编辑距离同样是 1（「袁凤仙」「袁凤鸣」），但他们会**在同一件里
         * 并列出现**（判决书首部把当事人同列）；而错字与正字**互斥**，同一件不会两者都有。
         * 故「从未同件共现」是判断二者互为错字的关键判据。
         */
        private final Map<String, Set<Integer>> partyNamePieces = new LinkedHashMap<>();
        /**
         * 角色栏抽取结果：角色 → 姓名 → 出现过的件序号集合。
         *
         * <p>来源是页级内部键 {@code party_roles}（AIMP 纯规则从文书首部角色栏解析，不落数据列）。
         * 记件序号而非件数：同一件里多页重复出现同一姓名只算一件，跨件计数才反映一致性——
         * 同名的两列冲突消解正是按件数裁决。
         */
        private final Map<String, Map<String, Set<Integer>>> roleNamePieces = new LinkedHashMap<>();
        /**
         * 责任者出现件数/件序号：与当事人、角色栏姓名一起喂给卷级实体注册表。
         * 实体的同一性不能只看当事人列——营业执照等证照的责任者只在件级出现，
         * 若封面 OCR 少一笔（「闽建／间建」），只有把责任者也作为观察值才能归并。
         */
        private final Map<String, Integer> responsiblePartyCounts = new LinkedHashMap<>();
        private final Map<String, Set<Integer>> responsiblePartyPieces = new LinkedHashMap<>();
        /** 卷级实体注册表：resolveElements 中构建，供列归并与角色栏校验共用 */
        private VolumeEntityRegistry entityRegistry;
        /**
         * 卷级「代理人」列：取第一个非空代理人类角色的名单，不跨角色并集。
         *
         * <p>代理人不在卷级当事人名单里（其来源是 AIMP 独立结果键 {@code agent_roles}），
         * 故不做「必须出现在当事人名单中」的交叉校验，改用轻校验（去机构名、控长度）。</p>
         */
        private static final List<String> AGENT_ROLE_ORDER = Arrays.asList(
                "委托诉讼代理人", "委托代理人", "诉讼代理人", "代理人", "辩护人");
        /** 代理人姓名长度上限：律所名/机构名常被角色栏带进来，按字符长度先滤一遍 */
        private static final int AGENT_NAME_MAX_LEN = 8;
        /** 代理人取值里法院/律所等机构名的后缀：机构不是自然人代理人 */
        private static final List<String> AGENT_ORG_SUFFIXES = Arrays.asList(
                "公司", "银行", "事务所", "律师事务所", "法律服务所", "中心", "委员会",
                "协会", "学会", "法院", "检察院", "公安局", "政府", "管理局", "管理处",
                "办公室", "学校", "大学", "学院", "医院", "集团", "合作社", "厂", "店");
        /** 卷级要素的来源页：key → 取值 → 候选页，跨件累加，供「卷级」表点击定位 */
        private final Map<String, Map<String, List<AimpLlmClient.ElementCandidate>>> elementPageSources =
                new LinkedHashMap<>();
        /** 件成文日期 → 来源候选页：卷级「起始时间／终止时间」点回取到该日期的那一页 */
        private final Map<String, List<AimpLlmClient.ElementCandidate>> datePageSources = new LinkedHashMap<>();
        /**
         * 件级「原告」「被告」取值：件序号 → 该件中出现过的卷级原告/被告名单成员（全角逗号分隔）。
         *
         * <p>判定是统一逻辑：卷级名单落定后，用「该件内出现过的姓名」与卷级原告/被告名单求交，
         * 适用于全部材料（起诉状/答辩状/判决书/笔录/证件等），不限于笔录。
         * 双方都出现的件（判决书、答辩状含对方姓名等）两列都填；一个都不出现的件两列留空。</p>
         */
        private final Map<Integer, String> piecePlaintiffs = new LinkedHashMap<>();
        private final Map<Integer, String> pieceDefendants = new LinkedHashMap<>();
        /** 件级「第三人」「代理人」取值：判定口径同原被告（件内出现过的名单成员求交） */
        private final Map<Integer, String> pieceThirds = new LinkedHashMap<>();
        private final Map<Integer, String> pieceAgents = new LinkedHashMap<>();
        /** 件内页级当事人名：件序号 → 姓名集合（AIMP 页级 dangshiren 候选，含笔录页的被询问人） */
        private final Map<Integer, Set<String>> piecePagePartyNames = new LinkedHashMap<>();
        /** 件序号 → 卷内表行号：卷级名单落定后回填件级两列用 */
        private final Map<Integer, Integer> pieceRowIndexes = new LinkedHashMap<>();
        /** 本卷首件的首页候选：卷级行点击要素以外的列时定位到这里 */
        ObjectNode firstPieceStart;
        /** 本卷第 1 页文件名：首件首页信息缺失（如 PDF 模式）时的兜底定位，保证每卷都能点回一页 */
        String firstPageFileName;
        String minDate;
        String maxDate;
        int totalPages;

        /** 密级档位：数值越大越严，整卷取最高档；「非密」等非标准表述视同「公开」 */
        private static final Map<String, Integer> SECURITY_RANKS = Map.of(
                "公开", 1, "非密", 1, "不涉密", 1, "普通", 1,
                "内部", 2, "秘密", 3, "机密", 4, "绝密", 5);

        /** 开放状态档位：整卷从严，取最受限的一档（控制 > 延期开放 > 开放） */
        private static final Map<String, Integer> OPEN_STATUS_RANKS = Map.of(
                "开放", 1, "主动公开", 1, "延期开放", 2, "控制", 3, "不开放", 3, "限制使用", 3);

        VolumeSummary(String caseNo, String folderPath) {
            this.caseNo = caseNo;
            this.folderPath = folderPath;
        }

        /** 不带来源页信息的累加：仅汇总取值，不建页定位 */
        void add(String responsibleParty, String date, int pages, String title,
                 Map<String, String> values) {
            add(responsibleParty, date, pages, title, values, null, null);
        }

        void add(String responsibleParty, String date, int pages, String title,
                 Map<String, String> values,
                 Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                 ObjectNode pieceStart) {
            add(responsibleParty, date, pages, title, values, candidates, pieceStart, -1);
        }

        void add(String responsibleParty, String date, int pages, String title,
                 Map<String, String> values,
                 Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                 ObjectNode pieceStart, int rowIndex) {
            // 每落一件就是卷内的一份文件：卷内文件份数按件累加（见 docs 3.4）
            pieceCount++;
            if (rowIndex >= 0) {
                pieceRowIndexes.put(pieceCount, rowIndex);
            }
            if (firstPieceStart == null && pieceStart != null) {
                firstPieceStart = pieceStart;
            }
            if (responsibleParty != null && !responsibleParty.trim().isEmpty()) {
                String rp = responsibleParty.trim();
                responsibleParties.add(rp);
                // 责任者也是实体观察值：证照/文书责任者与封面名单的一字之差要靠注册表归并
                responsiblePartyCounts.merge(rp, 1, Integer::sum);
                responsiblePartyPieces.computeIfAbsent(rp, k -> new LinkedHashSet<>()).add(pieceCount);
                // 识别制作机关是否为法院：全称含"法院"，也兼容"××中院""××高院"这类简称
                if (rp.contains("法院") || rp.endsWith("中院") || rp.endsWith("高院")) {
                    courtCounts.merge(rp, 1, Integer::sum);
                }
            }
            if (date != null && !date.trim().isEmpty()) {
                String d = date.trim();
                if (minDate == null || d.compareTo(minDate) < 0) {
                    minDate = d;
                }
                if (maxDate == null || d.compareTo(maxDate) > 0) {
                    maxDate = d;
                }
                // 记下该日期取自哪几页：卷级「起始时间／终止时间」要能点回取值那一页
                collectDatePages(d, candidates);
            }
            if (title != null && !title.trim().isEmpty()) {
                pieceTitles.add(title.trim());
                String[] causeAndDocType = TitleSplitter.splitCauseAndDocType(title);
                if (!causeAndDocType[0].isEmpty()) {
                    causes.add(causeAndDocType[0]);
                }
                if (!causeAndDocType[1].isEmpty()) {
                    docTypes.add(causeAndDocType[1]);
                }
            }
            // 角色栏是页级内部键，不在卷级要素清单里：单独累加，供卷级原告/被告归并
            collectPartyRoles(values, candidates);
            // 件内出现过的当事人名（页级候选）：卷级名单落定后按它判定本件属于原告方还是被告方
            collectPiecePageParties(candidates);
            if (values != null) {
                for (String key : ExtractionTemplate.VOLUME_LEVEL_ELEMENT_KEYS) {
                    String v = trimToNull(values.get(key));
                    if (v == null) continue;
                    if ("dangshiren".equals(key)) {
                        // 当事人是多值：逐个人名累加件数、来源页，并记下所在件序号
                        // （件序号供「从未同件共现」判错字用，见 mergePartyNames）
                        for (String name : normalizePartyNames(v).split("，")) {
                            if (name.isEmpty()) continue;
                            partyNames.add(name);
                            partyNameCounts.merge(name, 1, Integer::sum);
                            partyNamePieces.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(pieceCount);
                            collectElementPages(key, name, candidates, name);
                        }
                    } else if ("jiean_fangshi".equals(key)) {
                        keepLatest(key, v, date);
                        collectElementPages(key, v, candidates, null);
                    } else if ("miji".equals(key) || "kaifang_zhuangtai".equals(key)) {
                        keepStrictest(key, v);
                        collectElementPages(key, v, candidates, null);
                    } else {
                        elementCounts.computeIfAbsent(key, k -> new LinkedHashMap<>())
                                .merge(v, 1, Integer::sum);
                        collectElementPages(key, v, candidates, null);
                    }
                }
            }
            totalPages += pages;
        }

        /**
         * 记录某要素取值对应的来源候选页（跨件累加，供「卷级」表点击定位）。
         *
         * nameFilter 非空时按「候选取值包含该姓名」筛选——当事人拆出来的是单个人名，与候选原值
         * （可能带「原告」称谓、含多人）不完全相等；否则按候选取值与该取值相等筛选，
         * 筛不出时回退用该件的全部候选页，至少保证能定位到该件。
         */
        private void collectElementPages(String key, String value,
                                         Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                                         String nameFilter) {
            if (candidates == null) return;
            List<AimpLlmClient.ElementCandidate> list = candidates.get(key);
            if (list == null || list.isEmpty()) return;
            List<AimpLlmClient.ElementCandidate> matched = new ArrayList<>();
            for (AimpLlmClient.ElementCandidate c : list) {
                if (nameFilter != null) {
                    if (c.value != null && c.value.contains(nameFilter)) matched.add(c);
                } else if (value.equals(c.value)) {
                    matched.add(c);
                }
            }
            if (matched.isEmpty()) {
                if (nameFilter != null) return;
                matched = list;
            }
            elementPageSources.computeIfAbsent(key, k -> new LinkedHashMap<>())
                    .computeIfAbsent(value, k -> new ArrayList<>())
                    .addAll(matched);
        }

        /** 取该要素最终取值对应的来源候选页（按页去重保序），供「卷级」表点击定位到页 */
        List<AimpLlmClient.ElementCandidate> pageSourcesFor(String key) {
            // 由角色栏汇总的列：来源页登记在角色栏内部键名下（代理人另在 agent_roles）
            String sourceKey = isRoleColumn(key) ? roleSourceKey(key) : key;
            Map<String, List<AimpLlmClient.ElementCandidate>> byValue = elementPageSources.get(sourceKey);
            String value = volumeElements.get(key);
            if (byValue == null || value == null) return Collections.emptyList();
            // 多值并集（当事人、原告、被告）：按名单顺序把每个人的来源页合并去重
            List<String> keys = isMultiPartyKey(key)
                    ? Arrays.asList(value.split("，")) : Collections.singletonList(value);
            List<AimpLlmClient.ElementCandidate> merged = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (String k : keys) {
                for (AimpLlmClient.ElementCandidate c : byValue.getOrDefault(k, Collections.emptyList())) {
                    String mark = c.page + "|" + (c.fileName == null ? "" : c.fileName);
                    if (seen.add(mark)) merged.add(c);
                }
            }
            return merged;
        }

        /** 记下件成文日期取自哪几页：卷级「起始时间／终止时间」按日期取值匹配候选页 */
        private void collectDatePages(String date,
                                      Map<String, List<AimpLlmClient.ElementCandidate>> candidates) {
            if (candidates == null) return;
            List<AimpLlmClient.ElementCandidate> list = candidates.get("date");
            if (list == null || list.isEmpty()) return;
            // 候选值是页面原文（可能写作「2023年9月28日」），与规范化后的成文日期不同形，
            // 比较前统一规范化；实在匹配不上时退到该件全部日期候选页，避免整卷时间列无处可点
            List<AimpLlmClient.ElementCandidate> matched = new ArrayList<>();
            List<AimpLlmClient.ElementCandidate> all = new ArrayList<>();
            for (AimpLlmClient.ElementCandidate c : list) {
                if (c.value == null) continue;
                all.add(c);
                if (date.equals(normalizeDate(c.value))) {
                    matched.add(c);
                }
            }
            List<AimpLlmClient.ElementCandidate> picked = matched.isEmpty() ? all : matched;
            if (!picked.isEmpty()) {
                datePageSources.computeIfAbsent(date, k -> new ArrayList<>()).addAll(picked);
            }
        }

        /** 卷级「起始时间／终止时间」的来源页：按该日期取值取候选页，去重保序 */
        List<AimpLlmClient.ElementCandidate> dateSourcesFor(String date) {
            List<AimpLlmClient.ElementCandidate> list = date == null
                    ? null : datePageSources.get(date);
            if (list == null || list.isEmpty()) return Collections.emptyList();
            List<AimpLlmClient.ElementCandidate> merged = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (AimpLlmClient.ElementCandidate c : list) {
                String mark = c.page + "|" + (c.fileName == null ? "" : c.fileName);
                if (seen.add(mark)) merged.add(c);
            }
            return merged;
        }

        /**
         * 构建卷级实体注册表（EntityObservation → CanonicalEntity）。
         *
         * <p>观察值三路汇总：卷级当事人列、角色栏各角色姓名、件级责任者。计数与
         * 「出现过哪些件」一并传入，由注册表统一按「统一容错 + 从未共件 + 多数票」
         * 选举规范名与别名——不再在每处各写一套编辑距离规则。</p>
         */
        private void buildEntityRegistry() {
            Map<String, Integer> counts = new LinkedHashMap<>();
            Map<String, Set<Integer>> occurrences = new LinkedHashMap<>();
            mergeObservations(counts, occurrences, partyNameCounts, partyNamePieces, 1);
            for (Map<String, Set<Integer>> byName : roleNamePieces.values()) {
                for (Map.Entry<String, Set<Integer>> e : byName.entrySet()) {
                    int times = Math.max(1, e.getValue() == null ? 1 : e.getValue().size());
                    for (int i = 0; i < times; i++) {
                        mergeObservation(counts, occurrences, e.getKey(), e.getValue(), 1);
                    }
                }
            }
            // 责任者（证照/文书印面名称）比封面手写/OCR 名单更可信：权重 3，
            // 既用于平票裁决，也让「真实登记名」在多数票里胜出（FJ01 闽建/间建）。
            mergeObservations(counts, occurrences, responsiblePartyCounts, responsiblePartyPieces, 3);
            // 责任者（印面名称）作为权威来源：计数冲突与共现时都以印面名为准
            entityRegistry = VolumeEntityRegistry.build(counts, occurrences,
                    new LinkedHashSet<>(responsiblePartyCounts.keySet()));
            if (entityRegistry.hasAliases()) {
                StringBuilder detail = new StringBuilder();
                for (VolumeEntityRegistry.Entity entity : entityRegistry.entities()) {
                    if (detail.length() > 0) detail.append("；");
                    detail.append(entity.canonical).append(" ← ").append(entity.aliases);
                }
                logger.info("卷 {} 实体注册表归并 {} 组：{}", folderPath,
                        entityRegistry.entities().size(), detail);
            }
        }

        private static void mergeObservations(Map<String, Integer> counts,
                                              Map<String, Set<Integer>> occurrences,
                                              Map<String, Integer> srcCounts,
                                              Map<String, Set<Integer>> srcOccurrences,
                                              int weight) {
            for (Map.Entry<String, Integer> e : srcCounts.entrySet()) {
                // 计数按「源次数 × 来源权重」累加，保持原有的件数语义
                for (int i = 0; i < Math.max(1, e.getValue() == null ? 1 : e.getValue()); i++) {
                    mergeObservation(counts, occurrences, e.getKey(),
                            srcOccurrences.get(e.getKey()), weight);
                }
            }
        }

        private static void mergeObservation(Map<String, Integer> counts,
                                             Map<String, Set<Integer>> occurrences,
                                             String name, Collection<Integer> marks,
                                             int weight) {
            if (name == null || name.trim().isEmpty()) return;
            String key = name.trim();
            counts.merge(key, Math.max(1, weight), Integer::sum);
            // marks 只用来记录「出现过哪些件」，计数由调用方按源次数 × 权重给出
            if (marks != null && !marks.isEmpty()) {
                occurrences.computeIfAbsent(key, k -> new LinkedHashSet<>()).addAll(marks);
            }
        }

        /**
         * 当事人名单去噪：以「件间一致性」为判据，而非固定阈值。
         *
         * 卷内只要有重复出现的当事人，就说明存在可对照的一致性信号——此时只出现在一个件上的
         * 取值没有旁证，多为该页误读（错字、乱抽的"原告/被告"等），剔除；
         * 若整卷所有取值都只出现一次，则本卷根本没有可对照的信号，"只出现一次"不再是噪声特征
         * （小卷、当事人本就单一），此时全部计入，避免把真实当事人删光。
         */
        private List<String> distinctPartyNames() {
            boolean hasRepeat = false;
            for (int count : partyNameCounts.values()) {
                if (count > 1) {
                    hasRepeat = true;
                    break;
                }
            }
            if (!hasRepeat) return new ArrayList<>(partyNames);
            List<String> kept = new ArrayList<>();
            for (String name : partyNames) {
                if (partyNameCounts.getOrDefault(name, 0) > 1) kept.add(name);
            }
            return kept;
        }

        /**
         * 当事人错别字归并：手写材料（答辩状、上诉状、笔录等）把「袁凤莲」写成「袁风莲」，只靠
         * 件间重复次数删不掉——错字同样会重复出现在多个件上。
         *
         * 判据不能只看编辑距离：兄弟姐妹常只差一个字，彼此编辑距离同样是 1（「袁凤仙」「袁凤鸣」），
         * 单凭字面无法区分谁是错字。但二者有两点本质差异：
         *   1．兄弟姐妹会在**同一件里并列出现**（判决书首部把当事人同列），而错字与正字**互斥**，
         *      同一件不会两者都有——故要求「从未同件共现」；
         *   2．错字是少数派，正字在卷内出现的件数更多——故取「件数最多的近邻」（众数）作为正字。
         * 两个条件都满足才归并；出现并列时保持原样（裁决不了就不动）。
         */
        private List<String> mergePartyNames(List<String> names) {
            if (names.size() < 2) return names;
            if (entityRegistry == null) return names;
            Map<String, String> redirect = new LinkedHashMap<>();
            for (String name : names) {
                String canonical = entityRegistry.canonicalOf(name);
                if (canonical != null && !canonical.isEmpty() && !canonical.equals(name)) {
                    redirect.put(name, canonical);
                }
            }
            if (redirect.isEmpty()) return names;
            // 来源页一并迁到纠正后的名字上，卷级行的点击定位不丢页
            Map<String, List<AimpLlmClient.ElementCandidate>> byValue = elementPageSources.get("dangshiren");
            if (byValue != null) {
                Map<String, List<AimpLlmClient.ElementCandidate>> rebuilt = new LinkedHashMap<>();
                for (Map.Entry<String, List<AimpLlmClient.ElementCandidate>> e : byValue.entrySet()) {
                    rebuilt.computeIfAbsent(redirect.getOrDefault(e.getKey(), e.getKey()),
                            k -> new ArrayList<>()).addAll(e.getValue());
                }
                elementPageSources.put("dangshiren", rebuilt);
            }
            return entityRegistry.canonicalList(names);
        }

        /**
         * 结案方式取最终结论：按件成文日期比较，取最晚一件的取值。
         * 过程性记载（如调解笔录页抽到的「调解」）会被其后判决书的「判决」覆盖。
         */
        private void keepLatest(String key, String value, String date) {
            String best = elementDates.get(key);
            String d = date == null ? "" : date.trim();
            if (best == null || d.compareTo(best) > 0) {
                elementDates.put(key, d);
                volumeElements.put(key, value);
            }
        }

        /** 密级、开放状态整卷从严：取档位最高的一档 */
        private void keepStrictest(String key, String value) {
            Map<String, Integer> ranks = "miji".equals(key) ? SECURITY_RANKS : OPEN_STATUS_RANKS;
            Integer prev = volumeElements.containsKey(key)
                    ? ranks.getOrDefault(volumeElements.get(key), -1)
                    : null;
            if (prev == null || ranks.getOrDefault(value, -1) > prev) {
                volumeElements.put(key, value);
            }
        }

        /** 汇总落定：众数类要素取出现件数最多的取值，当事人取并集。幂等，可重复调用 */
        void resolveElements() {
            buildEntityRegistry();
            for (Map.Entry<String, Map<String, Integer>> entry : elementCounts.entrySet()) {
                String best = null;
                int bestCount = 0;
                for (Map.Entry<String, Integer> count : entry.getValue().entrySet()) {
                    if (count.getValue() > bestCount) {
                        bestCount = count.getValue();
                        best = count.getKey();
                    }
                }
                if (best != null) {
                    volumeElements.put(entry.getKey(), best);
                }
            }
            List<String> names = mergePartyNames(distinctPartyNames());
            if (!names.isEmpty()) {
                volumeElements.put("dangshiren", String.join("，", names));
            }
            // 交叉校验基线用归并后的最终名单，与卷级「当事人」列同源：
            // 已从当事人列剔除的噪声不得再放行角色栏姓名
            resolvePartyRoles(names);
        }

        /** 卷级角色栏汇总列：原告/被告/第三人/代理人；来源页登记在角色栏内部键名下 */
        private static boolean isRoleColumn(String key) {
            return "yuangao".equals(key) || "beigao".equals(key)
                    || "disanren".equals(key) || "dailiren".equals(key);
        }

        /** 角色栏内部键：第三人随 party_roles，代理人随独立键 agent_roles */
        private static String roleSourceKey(String key) {
            return "dailiren".equals(key) ? "agent_roles" : "party_roles";
        }

        /** 按全角逗号拆分的多值要素：当事人、原告、被告、第三人、代理人 */
        private static boolean isMultiPartyKey(String key) {
            return "dangshiren".equals(key) || isRoleColumn(key);
        }

        /**
         * 累加本件的角色栏：逐页解析 {@code party_roles}（角色 → 姓名数组的 JSON）。
         *
         * <p>取<b>全部页候选</b>而不是件级合并后的单一值：件级合并只保留置信度最高那一页，
         * 而一件内的多份文书（如判决书＋送达回证）可能各自带角色栏，全部解析才能召回完整名单。
         * 件序号用同一件的当前 {@code pieceCount}，多页重复不会重复计件。
         */
        private void collectPartyRoles(Map<String, String> values,
                                       Map<String, List<AimpLlmClient.ElementCandidate>> candidates) {
            collectRoleValues("party_roles", values, candidates);
            // 代理人是独立结果键（AIMP 侧刻意不混入 party_roles，避免影响判方）
            collectRoleValues("agent_roles", values, candidates);
        }

        /** 解析某一角色栏内部键（party_roles / agent_roles）的全部页候选并累加到件级角色表 */
        private void collectRoleValues(String sourceKey, Map<String, String> values,
                                       Map<String, List<AimpLlmClient.ElementCandidate>> candidates) {
            List<String> texts = new ArrayList<>();
            if (candidates != null) {
                for (AimpLlmClient.ElementCandidate c : candidates.getOrDefault(
                        sourceKey, Collections.emptyList())) {
                    String v = trimToNull(c.value);
                    if (v != null && !texts.contains(v)) texts.add(v);
                }
            }
            if (texts.isEmpty() && values != null) {
                String v = trimToNull(values.get(sourceKey));
                if (v != null) texts.add(v);
            }
            for (String text : texts) {
                for (Map.Entry<String, List<String>> e : parsePartyRoles(text).entrySet()) {
                    Map<String, Set<Integer>> byName =
                            roleNamePieces.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>());
                    for (String name : e.getValue()) {
                        byName.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(pieceCount);
                        // 来源页：按「候选取值（整页角色栏 JSON）包含该姓名」筛出该姓名所在页
                        collectElementPages(sourceKey, name, candidates, name);
                    }
                }
            }
        }

        /**
         * 记录本件页级当事人候选（AIMP 页级 {@code dangshiren}，可能带「原告」「被告」称谓）。
         * 笔录类件的页级当事人就是被询问人本人，正是件级区分原被告所需的信息。
         */
        private void collectPiecePageParties(
                Map<String, List<AimpLlmClient.ElementCandidate>> candidates) {
            if (candidates == null) return;
            Set<String> names = new LinkedHashSet<>();
            for (AimpLlmClient.ElementCandidate c :
                    candidates.getOrDefault("dangshiren", Collections.emptyList())) {
                String v = trimToNull(c.value);
                if (v == null) continue;
                for (String name : normalizePartyNames(v).split("，")) {
                    if (!name.isEmpty()) names.add(name);
                }
            }
            if (!names.isEmpty()) {
                piecePagePartyNames.put(pieceCount, names);
            }
        }

        /** 解析角色栏 JSON（{@code {"原告":["张三"],"被告":["李四"]}}）；非法文本按无角色处理 */
        private static Map<String, List<String>> parsePartyRoles(String json) {
            Map<String, List<String>> roles = new LinkedHashMap<>();
            try {
                JsonNode node = mapper.readTree(json);
                if (node == null || !node.isObject()) return roles;
                Iterator<Map.Entry<String, JsonNode>> it = node.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    String role = e.getKey() == null ? "" : e.getKey().trim();
                    JsonNode arr = e.getValue();
                    if (role.isEmpty() || arr == null || !arr.isArray()) continue;
                    List<String> names = roles.computeIfAbsent(role, k -> new ArrayList<>());
                    for (JsonNode n : arr) {
                        String name = n.asText("").trim();
                        if (!name.isEmpty() && !names.contains(name)) names.add(name);
                    }
                }
            } catch (Exception e) {
                logger.debug("party_roles 不是合法 JSON，已忽略: {}", json);
            }
            return roles;
        }

        /**
         * 按审级/案件类型把角色栏归并到卷级「原告」「被告」（映射见设计文档 3.4）。
         *
         * <p>每个列只取**第一个非空角色**的名单，不跨角色并集：二审卷的「上诉人」可能原本是
         * 被告，把上诉人与原审原告并成一列会把双方混起来。同名同时落入两列时，以件数多者为准；
         * 件数相同则两列都丢弃（宁空勿错）。
         *
         * @param knownParties 归并后的卷级当事人名单（与「当事人」列同源）；空名单表示不校验
         */
        private void resolvePartyRoles(List<String> knownParties) {
            List<String> plaintiffs = firstRoleNames(PLAINTIFF_ROLE_ORDER);
            List<String> defendants = firstRoleNames(DEFENDANT_ROLE_ORDER);
            List<String> thirds = firstRoleNames(THIRD_ROLE_ORDER);
            List<String> agents = firstRoleNames(AGENT_ROLE_ORDER);
            if (plaintiffs.isEmpty() && defendants.isEmpty()
                    && thirds.isEmpty() && agents.isEmpty()) {
                return;
            }
            List<String> keptPlaintiffs = new ArrayList<>();
            List<String> keptDefendants = new ArrayList<>();
            for (String name : plaintiffs) {
                Set<Integer> pieces = rolePieceSet(PLAINTIFF_ROLE_ORDER, name);
                Set<Integer> other = rolePieceSet(DEFENDANT_ROLE_ORDER, name);
                if (other.isEmpty() || pieces.size() > other.size()) {
                    keptPlaintiffs.add(name);
                } else {
                    logger.info("卷 {} 角色栏姓名「{}」同时出现在原告/被告两列且件数不占优，已丢弃", caseNo, name);
                }
            }
            for (String name : defendants) {
                Set<Integer> pieces = rolePieceSet(DEFENDANT_ROLE_ORDER, name);
                Set<Integer> other = rolePieceSet(PLAINTIFF_ROLE_ORDER, name);
                if (other.isEmpty() || pieces.size() > other.size()) {
                    keptDefendants.add(name);
                }
            }
            List<String> finalPlaintiffs = keepKnownParties(keptPlaintiffs, "原告", knownParties);
            List<String> finalDefendants = keepKnownParties(keptDefendants, "被告", knownParties);
            // 第三人同属当事人（在卷级当事人名单里），沿用同一交叉校验；代理人不在名单，走轻校验
            List<String> finalThirds = keepKnownParties(thirds, "第三人", knownParties);
            List<String> finalAgents = filterAgentNames(agents);
            putPartyColumn("yuangao", "原告", finalPlaintiffs);
            putPartyColumn("beigao", "被告", finalDefendants);
            putPartyColumn("disanren", "第三人", finalThirds);
            putPartyColumn("dailiren", "代理人", finalAgents);
            // 卷级名单落定后再判件级列：件级与卷级同源，避免两处口径分叉
            resolvePiecePartyColumns(finalPlaintiffs, finalDefendants, finalThirds, finalAgents);
        }

        /** 代理人姓名轻校验：去机构名、控长度、去重保序（不做当事人名单交叉校验） */
        static List<String> filterAgentNames(List<String> names) {
            List<String> kept = new ArrayList<>();
            for (String raw : names) {
                String name = trimToNull(raw);
                if (name == null || name.length() < 2 || name.length() > AGENT_NAME_MAX_LEN) continue;
                boolean org = false;
                for (String suffix : AGENT_ORG_SUFFIXES) {
                    if (name.endsWith(suffix)) {
                        org = true;
                        break;
                    }
                }
                if (org) continue;
                if (!kept.contains(name)) kept.add(name);
            }
            return kept;
        }

        /**
         * 件级「原告」「被告」「第三人」「代理人」：卷级最终名单落定后，按「该件内出现过的姓名」与名单求交。
         *
         * <p>统一适用于正卷/副卷的全部材料：起诉状→原告列、答辩状→被告列、判决书双方两列都填、
         * 笔录按被询问人归属；名单为空则不判（与卷级准入条件同源，不臆造）。</p>
         */
        private void resolvePiecePartyColumns(List<String> plaintiffs, List<String> defendants,
                                              List<String> thirds, List<String> agents) {
            piecePlaintiffs.clear();
            pieceDefendants.clear();
            pieceThirds.clear();
            pieceAgents.clear();
            if (plaintiffs.isEmpty() && defendants.isEmpty()
                    && thirds.isEmpty() && agents.isEmpty()) {
                return;
            }
            for (int piece = 1; piece <= pieceCount; piece++) {
                putPieceHits(piecePlaintiffs, piece, plaintiffs);
                putPieceHits(pieceDefendants, piece, defendants);
                putPieceHits(pieceThirds, piece, thirds);
                putPieceHits(pieceAgents, piece, agents);
            }
        }

        /** 有命中才写件级列：空列表不落键，与「名单为空不判」的既有口径一致 */
        private void putPieceHits(Map<Integer, String> target, int piece, List<String> names) {
            String hits = joinPieceHits(piece, names);
            if (!hits.isEmpty()) target.put(piece, hits);
        }

        /** 件内命中的名单成员（全角逗号分隔）；一个都没有返回空串 */
        private String joinPieceHits(int piece, List<String> names) {
            List<String> hits = new ArrayList<>();
            for (String name : names) {
                if (pieceHasName(piece, name)) hits.add(name);
            }
            return String.join("，", hits);
        }

        /** 该件是否出现过该姓名：件级当事人、页级候选、角色栏三种来源任一命中 */
        private boolean pieceHasName(int piece, String name) {
            Set<Integer> pieces = partyNamePieces.get(name);
            if (pieces != null && pieces.contains(piece)) return true;
            Set<String> pageNames = piecePagePartyNames.get(piece);
            if (pageNames != null && pageNames.contains(name)) return true;
            for (Map<String, Set<Integer>> byName : roleNamePieces.values()) {
                Set<Integer> rolePieces = byName.get(name);
                if (rolePieces != null && rolePieces.contains(piece)) return true;
            }
            return false;
        }

        /** 件级两列取值（回填与测试用） */
        String piecePlaintiffsOf(int piece) {
            return piecePlaintiffs.getOrDefault(piece, "");
        }

        String pieceDefendantsOf(int piece) {
            return pieceDefendants.getOrDefault(piece, "");
        }

        String pieceThirdsOf(int piece) {
            return pieceThirds.getOrDefault(piece, "");
        }

        String pieceAgentsOf(int piece) {
            return pieceAgents.getOrDefault(piece, "");
        }

        /** 件序号 → 卷内表行号 */
        Map<Integer, Integer> pieceRowIndexes() {
            return pieceRowIndexes;
        }

        /** 按角色顺序取第一个非空角色的姓名名单（保序） */
        private List<String> firstRoleNames(List<String> roleOrder) {
            for (String role : roleOrder) {
                Map<String, Set<Integer>> byName = roleNamePieces.get(role);
                if (byName != null && !byName.isEmpty()) {
                    return new ArrayList<>(byName.keySet());
                }
            }
            return new ArrayList<>();
        }

        /** 某姓名在给定角色集合里出现过的件序号并集（同一件多页只算一件） */
        private Set<Integer> rolePieceSet(List<String> roleOrder, String name) {
            Set<Integer> pieces = new LinkedHashSet<>();
            for (String role : roleOrder) {
                Map<String, Set<Integer>> byName = roleNamePieces.get(role);
                if (byName == null) continue;
                Set<Integer> own = byName.get(name);
                if (own != null) pieces.addAll(own);
            }
            return pieces;
        }

        /**
         * 角色栏姓名与卷级当事人名单交叉校验（防 OCR 幻觉/正文误抽）。
         *
         * <p>当事人名单为空时不做校验：整卷当事人抽取失败，角色栏就是唯一来源。
         * 名单非空时，角色栏姓名必须在名单中出现；一字之差且只有唯一近邻时按名单正字纠正
         * （手写材料错字），无匹配或近邻有歧义的一律丢弃。
         *
         * <p><b>基线必须是 mergePartyNames 之后的最终名单</b>：与卷级「当事人」列同源。
         * 用未归并的原始累积集合会让「当事人」列已剔除的噪声继续放行角色栏姓名
         * （实测 SZ05-2025-M1-4821 的法定代表人王振华由此混入被告列）。
         *
         * @param knownParties 归并后的卷级当事人名单（与「当事人」列同源）
         */
        private List<String> keepKnownParties(List<String> names, String columnLabel,
                                              List<String> knownParties) {
            if (names.isEmpty() || knownParties.isEmpty()) return names;
            List<String> kept = new ArrayList<>();
            for (String name : names) {
                String canonical = canonicalPartyName(name, knownParties);
                if (canonical == null) {
                    logger.info("卷 {} 角色栏姓名「{}」未在件级当事人名单中出现，按疑似误抽丢弃（{} 列）",
                            caseNo, name, columnLabel);
                    continue;
                }
                if (!kept.contains(canonical)) kept.add(canonical);
            }
            return kept;
        }

        /** 角色栏姓名对齐到卷级当事人名单的规范名：查实体注册表，不在名单内返回 null */
        private String canonicalPartyName(String name, List<String> knownParties) {
            if (knownParties.contains(name)) return name;
            if (entityRegistry == null) return null;
            String canonical = entityRegistry.canonicalOf(name);
            // 多个近邻/平票时注册表不并，规范名即自身，此时若不在名单内按「疑似误抽」丢弃
            return canonical != null && knownParties.contains(canonical) ? canonical : null;
        }

        /**
         * 写入卷级角色栏汇总列并留痕：日志记下实际取用的角色与件数，便于后续调整二审、
         * 刑事等口径时核对（口径调整只改 PLAINTIFF/DEFENDANT/THIRD/AGENT_ROLE_ORDER）。
         */
        private void putPartyColumn(String key, String label, List<String> names) {
            if (names.isEmpty()) return;
            volumeElements.put(key, String.join("，", names));
            List<String> roleOrder = roleOrderOf(key);
            for (String role : roleOrder) {
                Map<String, Set<Integer>> byName = roleNamePieces.get(role);
                if (byName != null && byName.keySet().containsAll(names)) {
                    logger.info("卷 {} 卷级{}列取自角色「{}」", caseNo, label, role);
                    break;
                }
            }
        }

        /** 卷级角色栏列 → 归并角色顺序表 */
        private static List<String> roleOrderOf(String key) {
            if ("yuangao".equals(key)) return PLAINTIFF_ROLE_ORDER;
            if ("beigao".equals(key)) return DEFENDANT_ROLE_ORDER;
            if ("disanren".equals(key)) return THIRD_ROLE_ORDER;
            return AGENT_ROLE_ORDER;
        }

        /**
         * 卷级题名。当事人与案由齐全、且能识别出本卷立卷法院时，按诉讼档案著录惯例构成：
         * 「立卷法院」+「关于」+「当事人」+「案由」+「一案」+「的审级」+「诉讼档案」，
         * 例如「河北省张家口市中级人民法院关于袁连顺、袁凤莲与袁凤仙、袁凤鸣继承纠纷一案的二审诉讼档案」；
         * 条件不足时退回通用写法：「关于」+ 事由1、事由2、… +「的」+ 汇总文种
         * （文种唯一时取该文种，缺失或多种文种时兜底为「材料」）；
         * 事由条已自带「关于」或文种后缀时不重复叠加。
         */
        String volumeTitle() {
            String litigation = litigationVolumeTitle();
            if (litigation != null) return litigation;
            if (causes.isEmpty()) return "";
            String docType = docTypes.size() == 1
                    ? docTypes.iterator().next()
                    : TitleSplitter.FALLBACK_DOC_TYPE;
            // 事由条可能整条保留（尾段文种不在词表，见 TitleSplitter.splitCauseAndDocType），
            // 此时它自带「关于」前缀或文种后缀。按条去掉开头的「关于」；整体已含「关于」时不再
            // 补前缀，末尾已是文种时不再补后缀——否则会拼出「关于关于…」「…的通知的通知」。
            List<String> body = new ArrayList<>(causes.size());
            for (String cause : causes) {
                body.add(cause.startsWith("关于") ? cause.substring("关于".length()) : cause);
            }
            String joined = String.join("、", body);
            StringBuilder title = new StringBuilder();
            if (!joined.contains("关于")) {
                title.append("关于");
            }
            title.append(joined);
            if (!TitleSplitter.endsWithDocType(joined)) {
                title.append("的").append(docType);
            }
            return title.toString();
        }

        /** 诉讼档案卷级题名；要素不足时返回 null，由调用方退回通用写法 */
        private String litigationVolumeTitle() {
            String parties = volumeElements.get("dangshiren");
            String cause = volumeElements.get("anyou");
            if (parties == null || cause == null) return null;
            String court = volumeCourt();
            if (court == null) return null;
            StringBuilder sb = new StringBuilder(court)
                    .append("关于").append(abbreviateParties(parties)).append(cause).append("一案");
            String trialLevel = volumeElements.get("shenji");
            if (trialLevel != null) sb.append("的").append(trialLevel);
            return sb.append("诉讼档案").toString();
        }

        /** 本卷立卷法院：卷内制作文书件数最多的法院，避免取到原审法院；识别不出返回 null */
        String volumeCourt() {
            String court = null;
            int best = 0;
            for (Map.Entry<String, Integer> e : courtCounts.entrySet()) {
                if (e.getValue() > best) {
                    best = e.getValue();
                    court = e.getKey();
                }
            }
            return court;
        }

        /**
         * 本卷是否已形成结案文书（判决书／裁定书／调解书／结案登记表）。
         *
         * <p>结案方式只能由结案文书承载：随案（在办）卷在审理阶段截断，卷内没有这类文书，
         * 整卷尚无结案方式。此时若仍保留页级抽取到的「判决」「调解」等值（程序性文书正文里
         * 偶见的措辞被误抽），就会把「未结案」错误地表达成「已判决」。
         *
         * <p>「原审法院判决书」是二审卷收录的下级法院裁判（上诉材料），不是本卷结案文书，
         * 不能据此认定本卷已结案。
         */
        boolean hasClosingDocument() {
            for (String title : pieceTitles) {
                if (title.contains("原审")) {
                    continue;
                }
                if (title.contains("判决书") || title.contains("裁定书")
                        || title.contains("调解书") || title.contains("结案登记表")) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 卷级结案方式缺失时按卷内结案文书的文种补齐（取**最后一件**结案文书，即最终审级）。
         *
         * <p>结案方式本应来自封面著录页，但 mock/实际卷面常没有该栏目；页级又因「结案方式
         * 只能由结案文书承载」的约束不会把正文里的「判决」写进件级。故在卷级汇总时按
         * 文书类型确定性补齐：判决书→判决、调解书/调解协议→调解、准予撤诉→撤诉。
         * 只填空值，已有取值不动；普通裁定书（保全/管辖等）不参与，避免误判为结案。</p>
         */
        void inferClosingMethod() {
            String current = volumeElements.get("jiean_fangshi");
            if (current != null && !current.trim().isEmpty()) return;
            for (int i = pieceTitles.size() - 1; i >= 0; i--) {
                String title = pieceTitles.get(i);
                if (title == null || title.contains("原审")) continue;
                String method = null;
                if (title.contains("准予撤诉") || title.contains("撤诉裁定")) method = "撤诉";
                else if (title.contains("调解书") || title.contains("调解协议")) method = "调解";
                else if (title.contains("判决书")) method = "判决";
                if (method != null) {
                    volumeElements.put("jiean_fangshi", method);
                    return;
                }
            }
        }

        /** 案卷题名要求简练（GB/T 9705—2008 3.1.3.3）：当事人列前 3 位，第 4 位起以「等」概称 */
        private static String abbreviateParties(String parties) {
            String[] names = parties.split("，");
            if (names.length <= 3) return parties;
            return names[0] + "，" + names[1] + "，" + names[2] + "等";
        }
    }

    /**
     * 证件类件名：证件不是诉讼文书，证面上的签发日期／有效期不是「文书形成日期」，
     * 该件成文日期应留空（见 docs 3.4 决定五）。含「身份证明」以覆盖卷级分件生成的
     * 「原告身份证明」「被告身份证明」件。
     */
    private static final List<String> CERTIFICATE_PIECE_TITLES = Arrays.asList(
            "身份证明", "居民身份证", "常住人口登记表", "常住人口登记卡", "户口簿",
            "营业执照", "组织机构代码证", "企业信用信息公示报告", "法定代表人身份证明");

    /** 件名是否属于证件类件（身份证、户口簿、营业执照等）；件名可能带「原告/被告」前缀，用包含匹配 */
    static boolean isCertificatePiece(String title) {
        if (title == null) return false;
        String text = title.trim();
        if (text.isEmpty()) return false;
        for (String word : CERTIFICATE_PIECE_TITLES) {
            if (text.contains(word)) return true;
        }
        return false;
    }

    /**
     * 无署名材料：这些表格自身没有责任者栏，责任者应留空。
     * 模型容易把表格正文里提到的当事人／机关名当成责任者（实测 SZ05 的「证物处理单」
     * 被抽出正文中的「被告苏州恒盛精密机械有限公司」），故在件级确定性清空。
     */
    private static final List<String> NO_RESPONSIBLE_AUTHOR_TITLES = Arrays.asList(
            "证物处理单", "卷内目录", "备考表");

    /** 件名是否属于无署名材料（证物处理单等表格） */
    static boolean isNoResponsibleAuthorPiece(String title) {
        if (title == null) return false;
        String text = title.trim();
        if (text.isEmpty()) return false;
        for (String word : NO_RESPONSIBLE_AUTHOR_TITLES) {
            if (text.contains(word)) return true;
        }
        return false;
    }

    /** 诉讼地位称谓：当事人取值里出现这些字样时它不是当事人名称，件级规范化时剔除。长称谓在前 */
    private static final List<String> PARTY_ROLE_WORDS = Arrays.asList(
            "被申请执行人", "申请执行人", "被上诉人", "被申请人", "被执行人",
            "反诉原告", "反诉被告", "公诉机关",
            "上诉人", "申请人", "自诉人", "被害人", "被告人", "第三人",
            "原告", "被告");

    /**
     * 当事人取值的分隔符：标点与空白都可作分隔（模型回吐时两种都会出现）。
     * 冒号一并分隔——模型常回吐「上诉人：XXX」这种带冒号的写法。
     */
    private static final Pattern PARTY_NAME_SEPARATOR = Pattern.compile("[\\s\\u3000，,、;；/:：]+");

    /**
     * 件级要素规范化：把要素值整理成规范形式，作为「件级最终值」。
     *
     * 卷内列与卷级汇总都读这一份值——要素自身的规范化（称谓、分隔符、重复项）属件级策略，
     * 放在这里做一次；卷级只做跨件的聚合（并集、取最新、取最高档、众数、低频去噪），
     * 不重复实现件级规则。
     */
    static void normalizePieceValues(Map<String, String> values) {
        if (values == null) return;
        String parties = values.get("dangshiren");
        if (parties != null) {
            values.put("dangshiren", normalizePartyNames(parties));
        }
        // 其余要素的占位式取值同样清空，免得「责任者：XXX」这类内容进入件级与卷级结果
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (e.getValue() != null && isPlaceholderValue(e.getValue())) {
                e.setValue("");
            }
        }
        applyTitleConstraints(values);
    }

    /** 机关/公司/机构名的特征词：责任者对齐时不按个人姓名的前缀规则纠错 */
    private static final List<String> ORGANIZATION_WORDS = Arrays.asList(
            "公司", "法院", "检察院", "公安局", "分局", "派出所", "委员会", "事务所",
            "银行", "政府", "街道", "社区", "医院", "学校", "大学", "学院", "研究院",
            "研究所", "协会", "基金会", "中心", "大队", "支队", "办公室", "管理局",
            "管理处", "局", "厅", "部", "委");

    /**
     * 卷级当事人名单（责任者对齐的对照表）：角色栏各角色的姓名 + 各页规范化后的当事人。
     *
     * <p>只用于「个人姓名补漏字」，不改变当事人列本身。名单是整卷口径，
     * 故在件循环外算一次。</p>
     */
    private static List<String> collectPartyRoster(List<Map<String, String>> pageValues) {
        java.util.LinkedHashSet<String> roster = new java.util.LinkedHashSet<>();
        String roles = firstPartyRoles(pageValues);
        if (roles != null) {
            try {
                JsonNode root = mapper.readTree(roles);
                if (root != null && root.isObject()) {
                    java.util.Iterator<JsonNode> arrays = root.elements();
                    while (arrays.hasNext()) {
                        JsonNode arr = arrays.next();
                        if (!arr.isArray()) continue;
                        for (JsonNode node : arr) {
                            String name = stripPartyRole(node.asText("").trim());
                            if (!name.isEmpty() && !isPlaceholderValue(name)) roster.add(name);
                        }
                    }
                }
            } catch (Exception e) {
                logger.debug("卷级角色名单解析失败，责任者对齐改用页级当事人：{}", e.toString());
            }
        }
        for (Map<String, String> values : pageValues) {
            if (values == null) continue;
            String parties = values.get("dangshiren");
            if (parties == null || parties.trim().isEmpty()) continue;
            for (String name : normalizePartyNames(parties).split("，")) {
                if (!name.isEmpty() && !isPlaceholderName(name)) roster.add(name);
            }
        }
        return new ArrayList<>(roster);
    }

    /**
     * 责任者按卷级当事人名单纠错：OCR 漏字（手写签名「岳崇」实为「岳崇山」）靠字面自身
     * 无法发现，而卷级名单里同一人的完整写法是现成的对照。
     *
     * <p>纠错条件（全部满足才改）：</p>
     * <ol>
     *   <li>该姓名<b>不在</b>名单里——名单内的名字本身就是合法当事人（「张三」与「张三丰」
     *       同时存在时，「张三」不会被改成「张三丰」）；</li>
     *   <li>不是机关/公司/机构名——机构写法长短不一，不能用个人姓名的前缀规则去纠；</li>
     *   <li>名单里以它为<b>前缀</b>的姓名唯一，且长度差 1~2 字——只补漏字，不做任意编辑
     *       距离匹配，避免把「袁凤仙」「袁凤鸣」这类同姓近名互相并掉。</li>
     * </ol>
     * 多条责任者按分隔符逐个处理，保持原顺序。
     */
    static String alignResponsibleParty(String responsible, List<String> roster) {
        if (responsible == null || responsible.trim().isEmpty()
                || roster == null || roster.isEmpty()) {
            return responsible;
        }
        String[] tokens = PARTY_NAME_SEPARATOR.split(responsible);
        List<String> aligned = new ArrayList<>(tokens.length);
        for (String token : tokens) {
            String name = token == null ? "" : token.trim();
            if (name.isEmpty()) continue;
            aligned.add(alignPartyName(name, roster));
        }
        return aligned.isEmpty() ? responsible : String.join("，", aligned);
    }

    private static String alignPartyName(String name, List<String> roster) {
        if (roster.contains(name)) return name;
        if (isOrganizationName(name)) return name;
        String matched = null;
        for (String other : roster) {
            int diff = other.length() - name.length();
            if (diff < 1 || diff > 2) continue;
            if (!other.startsWith(name)) continue;
            if (matched != null) return name;   // 多个候补：裁决不了谁的写法是正字，宁可不改
            matched = other;
        }
        return matched == null ? name : matched;
    }

    /** 机关/公司/机构名：个人姓名极少超过 4 字（复姓 4 字以内），超长或含机构词一律不纠。 */
    private static boolean isOrganizationName(String name) {
        if (name.length() >= 5) return true;
        for (String word : ORGANIZATION_WORDS) {
            if (name.contains(word)) return true;
        }
        return false;
    }

    /** 名单项是否不是人名（占位符、称谓）：与人名去噪同口径，避免把「原告」当名单项。 */
    private static boolean isPlaceholderName(String name) {
        return isPlaceholderValue(name) || PARTY_ROLE_WORDS.contains(name);
    }

    /**
     * 件级取值权威：以**件首页**（标题页）的实际取值，覆盖跨页择优结果中的 题名/文号/责任者。
     *
     * <p>这三者是件的身份属性，权威载体就是件首页。跨页择优在得分并列时按「先出现者胜」取件内
     * 最早页的值——正常情形下即是件首页；但分件改写后件首页可能变化，或续页照抄前一页文号形成
     * 串页，择优便可能取到串入的取值。故以件首页实际取值做一次纠正：<b>件首页非空才覆盖，空值
     * 不覆盖</b>（缺失仍由跨页择优按序补上）。
     *
     * @return 可能因写入而被创建的行取值表（rowValues 为 null 且件首页确有取值时新建）
     */
    static Map<String, String> applyPieceStartAuthority(Map<String, String> rowValues,
                                                        Map<String, String> startPageValues) {
        if (startPageValues == null) return rowValues;
        for (String key : PIECE_START_AUTHORITY_KEYS) {
            String v = startPageValues.get(key);
            if (v == null || v.trim().isEmpty()) continue;
            if ("title".equals(key)) {
                // 件首页原件题名同样按编目口径清洗（去纯数字角标、去尾部括号补注），
                // 否则这一步会把页级原值回填，覆盖掉分件时已规范化的件名。
                v = TitleSplitter.cleanTitle(v);
                if (v.isEmpty()) continue;
            }
            if (rowValues == null) rowValues = new LinkedHashMap<>();
            rowValues.put(key, v);
        }
        return rowValues;
    }

    /**
     * 按「件题名」对责任者/文号做确定性约束。这类规则与件类型强绑定，放代码里兜底而不是继续堆
     * 提示词——诉讼档案提示词已经很长，继续加会拖慢提取、还会让小模型输出退化。
     *  - 身份证明类：责任者取证件本人／执照单位，模型若回吐签发机关（公安局、市场监督管理局…）按无依据清空；
     *  - 不编文号的材料（笔录、送达回证、送达地址确认书、身份证明、缴费凭证、记录类表格）：
     *    模型若把案号回填进来一律清空。
     */
    private static void applyTitleConstraints(Map<String, String> values) {
        String title = values.get("title");
        if (title == null || title.isEmpty()) return;
        String compact = title.replaceAll("[\\s\\u3000]+", "");
        if (containsAny(compact, IDENTITY_TITLE_HINTS)) {
            String responsible = values.get("responsible_party");
            if (responsible != null && containsAny(responsible, IDENTITY_ISSUER_HINTS)) {
                values.put("responsible_party", "");
            }
        }
        if (containsAny(compact, NO_DOC_NUMBER_TITLE_HINTS)) {
            values.put("document_number", "");
        }
    }

    private static boolean containsAny(String text, List<String> hints) {
        if (text == null) return false;
        for (String hint : hints) {
            if (text.contains(hint)) return true;
        }
        return false;
    }

    /**
     * 当事人值的件级规范化：按分隔符拆成单个当事人，剥掉「原告」「被告」等诉讼地位称谓，
     * 件内去重后以全角逗号重新拼接。整值都是称谓（如「原告，被告」）或占位符时返回空串。
     */
    static String normalizePartyNames(String text) {
        Set<String> names = new LinkedHashSet<>();
        for (String token : PARTY_NAME_SEPARATOR.split(text)) {
            String name = stripPartyRole(token);
            if (!name.isEmpty() && !isPlaceholderValue(name)) {
                names.add(name);
            }
        }
        return String.join("，", names);
    }

    /** 剥掉诉讼地位称谓：「原告沈建明」→「沈建明」；整个值就是称谓时返回空 */
    private static String stripPartyRole(String name) {
        for (String role : PARTY_ROLE_WORDS) {
            if (name.equals(role)) {
                return "";
            }
            if (name.length() > role.length() && name.startsWith(role)) {
                // 去掉称谓后可能还挂着冒号、顿号等残渣（「上诉人：沈建明」→「沈建明」）
                return name.substring(role.length()).replaceFirst("^[\\s\\u3000:：、,，]+", "");
            }
        }
        return name;
    }

    /**
     * 占位式取值：模型遇到「有栏位名、没有实际内容」时会回吐这类内容（例如栏位空白的
     * 「原告XXX，被告XXX」），无论落在哪个要素上都按空值处理——否则这些垃圾会一路进到
     * 件级与卷级结果里。
     */
    private static final Set<String> PLACEHOLDER_VALUES = new HashSet<>(Arrays.asList(
            "某某", "某", "姓名", "名称", "不详", "未知", "待定", "无", "同上", "略", "null", "n/a",
            // 提示词骨架里的示例人名会被模型照抄（实测「张三，李四」进入卷级当事人名单）
            "张三", "李四", "王五", "赵六", "小明", "小红"));

    /** 纯占位符号（X、×、○、※、下划线等）组成的取值 */
    private static final Pattern PLACEHOLDER_SYMBOLS = Pattern.compile("[XxＸ×〇○●※_\\-—.·]+");

    /** 身份证明类材料的题名特征：责任者取证件本人／执照单位，不取签发机关 */
    private static final List<String> IDENTITY_TITLE_HINTS = Arrays.asList(
            "身份证明", "身份证", "户口", "常住人口登记", "营业执照", "工作证", "驾驶证", "护照");

    /** 签发机关特征：出现在身份证明类材料的责任者位置上即为错值（公安局、市场监督管理局…） */
    private static final List<String> IDENTITY_ISSUER_HINTS = Arrays.asList(
            "公安局", "公安分局", "派出所", "市场监督管理", "监督管理局", "政务服务", "公证处");

    /** 按立卷规则不编文号的材料：当事人提交的材料、送达凭证、记录类表格 */
    private static final List<String> NO_DOC_NUMBER_TITLE_HINTS = Arrays.asList(
            "笔录", "送达回证", "送达地址确认书", "身份证明", "身份证", "户口", "常住人口登记",
            "缴费凭证", "缴款书", "证物处理单", "卷内目录", "快递单", "查询单", "存根", "回执");

    static boolean isPlaceholderValue(String value) {
        if (value == null) return true;
        String t = value.trim();
        if (t.isEmpty()) return true;
        if (PLACEHOLDER_VALUES.contains(t.toLowerCase())) return true;
        if (PLACEHOLDER_SYMBOLS.matcher(t).matches()) return true;
        // 纯标点/符号：剥离称谓后残留的冒号、顿号等
        return t.matches("[\\p{P}\\p{S}]+");
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "batch-title-extraction");
        t.setDaemon(true);
        return t;
    });
    private final Map<Long, Task> tasks = new ConcurrentHashMap<>();
    private final Object rowLock = new Object();
    private int rowsSinceSave;

    private BatchExtractionManager() {
    }

    public static BatchExtractionManager get() {
        return INSTANCE;
    }

    public Task start(long projectId, String rootPath, ExtractionTemplate template,
                      List<CustomElementType> customElements, String archiveCategory,
                      String archiveSubCategory, List<String> selectedKeys,
                      String aimpUrl, boolean disableCache,
                      boolean resume, List<String> completedUnits) {
        long scanStart = System.nanoTime();
        List<UnitScanner.Volume> units = template == ExtractionTemplate.BATCH_TITLE_CASE
                ? UnitScanner.scanCases(rootPath)
                : UnitScanner.scanVolumes(rootPath);
        Task task = new Task(projectId, rootPath, template, customElements,
                archiveCategory, archiveSubCategory, selectedKeys, units, disableCache,
                resume, completedUnits);
        task.tScanMs = (System.nanoTime() - scanStart) / 1_000_000;
        task.startedAt = System.currentTimeMillis();
        tasks.put(projectId, task);
        executor.submit(() -> run(task, aimpUrl));
        return task;
    }

    public Task getTask(long projectId) {
        return tasks.get(projectId);
    }

    public boolean cancel(long projectId) {
        Task task = tasks.get(projectId);
        if (task == null) return false;
        task.cancelRequested = true;
        return true;
    }

    /** 暂停：仅运行中的任务可暂停；做中的页会跑完，之后在边界原地等待 */
    public boolean pause(long projectId) {
        Task task = tasks.get(projectId);
        if (task == null || !STATUS_RUNNING.equals(task.status)) {
            return false;
        }
        task.paused = true;
        task.status = STATUS_PAUSED;
        task.message = "已暂停";
        return true;
    }

    /** 恢复：仅已暂停的任务可恢复；清标志后线程从断点继续 */
    public boolean resume(long projectId) {
        Task task = tasks.get(projectId);
        if (task == null || !STATUS_PAUSED.equals(task.status)) {
            return false;
        }
        task.paused = false;
        task.status = STATUS_RUNNING;
        task.message = null;
        return true;
    }

    /**
     * 暂停轮询：暂停期间在批/页边界原地等待，恢复后返回继续。
     * 用户在暂停期间点「停止」也能立刻退出（cancelRequested 置位即返回）。
     */
    private static void waitWhilePaused(Task task) {
        while (task.paused && !task.cancelRequested) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void run(Task task, String aimpUrl) {
        long t0 = System.nanoTime();
        try {
            executeExtraction(task, aimpUrl);
        } catch (Throwable t) {
            logger.error("Batch extraction task aborted", t);
            fail(task, t.toString());
        } finally {
            task.tExecMs = (System.nanoTime() - t0) / 1_000_000;
            logTimingSummary(task);
        }
    }

    /** 单段耗时：绝对毫秒 + 占总时比例 + 页均毫秒 */
    private static String timingSeg(String name, long ms, long total, int pages) {
        return String.format("%s=%dms(%.1f%%,%.0fms/页) ", name, ms,
                total > 0 ? ms * 100.0 / total : 0.0, ms / (double) pages);
    }

    /**
     * 批次结束输出一条耗时归因日志：各阶段绝对耗时 / 占比 / 页均。
     *
     * <p>「其他」= 执行总时长 − 已打点阶段之和，用于暴露未打点的开销（项目加载、兼容性握手、
     * 卷内条目筛选、卷级要素回填、预览与日志等）。分母含扫描阶段，与「OR 项目 created→modified」
     * 的口径接近，便于和实测 5.6s/页 对齐。
     */
    private void logTimingSummary(Task task) {
        long total = task.tScanMs + task.tExecMs;
        long accounted = task.tExtractMs + task.tSplitMs + task.tBacktrackMs
                + task.tMergeMs + task.tSaveMs;
        long other = Math.max(0, task.tExecMs - accounted);
        int pages = Math.max(1, task.processedPages);
        logger.info("[TIMING] 整批 {} 卷 {} 页 总计={}ms（扫描={}ms 执行={}ms）| {}{}{}{}{}其他={}ms",
                task.units.size(), task.processedPages, total, task.tScanMs, task.tExecMs,
                timingSeg("页级提取", task.tExtractMs, total, pages),
                timingSeg("卷级分件", task.tSplitMs, total, pages),
                timingSeg("层3回溯", task.tBacktrackMs, total, pages),
                timingSeg("归并写行", task.tMergeMs, total, pages),
                timingSeg("落盘", task.tSaveMs, total, pages),
                other);
    }

    private void executeExtraction(Task task, String aimpUrl) {
        AimpLlmClient client = new AimpLlmClient(aimpUrl);
        client.setDisableCache(task.disableCache);
        client.setArchiveCategory(task.archiveCategory);
        client.setArchiveSubCategory(task.archiveSubCategory);
        // 诉讼档案逐页独立提交：每页都按「首页」下发，否则续页会被引擎抑制题名/成文日期
        client.setPageIndependent(isPageIndependent(task));
        // 件内四级细分：仅诉讼档案 + 开关打开时下发，供 AIMP 补「材料首页无题名」的确定性题名
        client.setFourLevelSplit(isLitigationArchive(task)
                && ExtractionConfigStore.getBoolean("extraction.fourLevelPieceSplit", false));
        // 反馈片段按 OR 的中文列名归档（AIMP 结果键与列名不同名），映射口径与 recordPageMap 一致
        Map<String, String> feedbackFieldNames = new HashMap<>();
        feedbackFieldNames.put("title", "题名");
        feedbackFieldNames.put("responsible_party", "责任者");
        feedbackFieldNames.put("document_number", "文号");
        feedbackFieldNames.put("date", "成文日期");
        if (task.customElements != null) {
            for (CustomElementType ce : task.customElements) {
                feedbackFieldNames.put(ce.getKey(), ce.getName());
            }
        }
        client.setFeedbackFieldNames(feedbackFieldNames);
        AimpLlmClient.CompatibilityResult compat = client.checkCompatibility();
        if (!compat.reachable) {
            fail(task, "AIMP_SERVICE_UNAVAILABLE");
            return;
        }
        if (!compat.compatible) {
            fail(task, "AI服务模块版本不匹配：本扩展要求接口版本 " + compat.expectedApiVersions()
                    + "，当前模块为 " + compat.actualVersion() + "，请更新模块后重试");
            return;
        }
        // 握手成功即把对端版本记进日志：日后排查「某个版本出的问题」时可直接定位到模块提交
        logger.info("AIMP 服务握手成功：{}", compat.actualVersion());
        List<String> keys = task.selectedKeys != null && !task.selectedKeys.isEmpty()
                ? task.selectedKeys
                : Arrays.asList(task.template.getExtractionKeys());
        String keyList = String.join(",", keys);
        String customJson = CustomElementsCodec.toJson(task.customElements);
        // 页级并发度：页间彼此独立的档案按页并发（诉讼档案恒如此，其余门类需显式打开
        // extraction.documentPagesIndependent 开关）；未开启并发的门类逐页串行。
        // 前端据此决定预览的揭示节奏——串行到达即显示，并发按平均每页耗时逐条揭示。
        // 并发度取「高级设置」里的 extraction.pageConcurrency，未配置时用内置默认值。
        int configuredConcurrency = ExtractionConfigStore.getInt("extraction.pageConcurrency", PAGE_CONCURRENCY);
        task.pageConcurrency = isPageIndependent(task) ? Math.max(1, configuredConcurrency) : 1;
        Project project = ProjectManager.singleton.getProject(task.projectId);
        if (project == null) {
            fail(task, "Project not found: " + task.projectId);
            return;
        }
        task.innerSheet = project.getSheetData(BatchExtractionCommand.INNER_SHEET_ID);
        task.summarySheet = project.getSheetData(BatchExtractionCommand.SUMMARY_SHEET_ID);
        if (task.innerSheet != null) {
            project.setActiveSheet(BatchExtractionCommand.INNER_SHEET_ID);
        }
        restorePageMap(task, project);
        persistVolumeFieldList(task, project);
        try {
            int consecutiveFailures = 0;
            for (UnitScanner.Volume unit : task.units) {
                waitWhilePaused(task);
                if (task.cancelRequested) break;
                // 续跑：该卷上次已完整跑完并落盘（登记表 completedUnits 有据），直接沿用项目里
                // 已有的卷内/卷级结果，不再重算——卷级分件与层3 回溯都没有页级缓存，重算即重调 AIMP
                if (task.resume && task.completedUnits.contains(unit.name)) {
                    task.currentUnit = unit.name;
                    task.volumeIndex++;
                    task.processedFiles++;
                    task.processedPages += unit.pages.size();
                    task.message = "复用上次结果： " + unit.name;
                    task.persistProgress();
                    continue;
                }
                // 自愈：该卷若留下了「半截行」（上次在写行途中被强杀、未登记为已完成），
                // 先清掉再重跑，避免续跑把它算成两份
                pruneUnitRows(task, project, unit.name);
                task.currentUnit = unit.name;
                task.volumeIndex++;
                // 反馈上下文按卷切换：卷号即案卷号（卷目录名），页偏移默认从 0 起（PDF 件按件累加）
                client.setFeedbackContext(String.valueOf(task.projectId), unit.name);
                client.setFeedbackPageOffset(0);
                task.clearPagePreviews();
                // 耗时窗口同样按卷重置：新卷首批含新一轮启动开销，旧卷的历史不应影响本卷节奏
                task.resetPageTiming();
                // 件级计数：进入某件即计一件，与件内页数无关
                task.processedFiles++;
                task.unitFraction = 0d;
                // 件号仅在「同一案卷/文件夹」内保证唯一，案卷之间互不影响
                Set<String> usedPieceNos = new HashSet<>();
                String lastPieceNo = null;
                if (unit.pdfMode) {
                    // 卷内全局页号偏移：PDF 件登记的是「卷内第几页到第几页」，
                    // 而非 PDF 文件内部页号，否则同卷多件的页区间会全部重叠、比对时切错页
                    int pageOffset = 0;
                    for (int k = 0; k < unit.pages.size(); k++) {
                        waitWhilePaused(task);
                        if (task.cancelRequested) break;
                        String pdf = unit.pages.get(k);
                        String label = fileLabel(new File(pdf).getName(), k + 1, unit.pages.size());
                        // 件号：取文件名中“从后往前的 3 位 0 开头数字子串”，取不到或卷内冲突时基于前一件号递推
                        String pieceNo = allocatePieceNumber(new File(pdf).getName(), usedPieceNos, lastPieceNo);
                        lastPieceNo = pieceNo;
                        int pagesBefore = task.processedPages;
                        int totalBefore = task.totalPages;
                        task.message = "正在提交： " + label;

                        // 件级缓存：PDF 路径里一「件」= 一整份 PDF（含多页），整份提交 + 轮询是这条
                        // 路径最贵的一步。命中即整份跳过 AIMP，于是「暂停恢复 / 停止后重启 / 崩溃重启 /
                        // 就地重跑」都能续跑，已识别过的 PDF 件不重做。键＝文件路径+大小+mtime+提取参数；
                        // PDF 分支本就不传页间上下文，故上下文为空。用户勾「禁用缓存」时读写都跳过。
                        String cacheKey = task.disableCache ? null
                                : ExtractionPageCache.keyFor(pdf, keyList, customJson,
                                        task.archiveCategory, task.archiveSubCategory, null);
                        AimpLlmClient.ExtractPageResult r =
                                cacheKey == null ? null : ExtractionPageCache.load(cacheKey);
                        boolean fromCache = r != null;
                        if (fromCache) {
                            // 命中：没有轮询可依据，用缓存里的 pageCount 复原「已处理页数」与
                            // totalPages 修正（等价于轮询探明 realPages 后做的那次修正）
                            task.message = "复用已识别结果： " + label;
                            int cachedPages = Math.max(1, r.pageCount);
                            if (cachedPages > 1) task.totalPages = totalBefore + cachedPages - 1;
                            task.processedPages = pagesBefore + cachedPages;
                            task.persistProgress();
                            task.unitFraction = (k + 1) / (double) Math.max(1, unit.pages.size());
                        }

                        if (!fromCache) {
                            // 反馈片段页号口径 = 卷内绝对页序：本件之前累计的页数即偏移
                            client.setFeedbackPageOffset(pageOffset);
                            r = client.submitAsync(pdf, keyList, customJson);
                            if (!r.success || r.taskId == null || r.taskId.isEmpty()) {
                                consecutiveFailures++;
                                task.failedPages++;
                                task.processedPages = pagesBefore + 1;
                                task.unitFraction = (k + 1) / (double) Math.max(1, unit.pages.size());
                                TitleSplitter.Piece p = new TitleSplitter.Piece();
                                // 提交失败也按 1 页占位，保证后续件的卷内页号不重叠
                                p.startPage = pageOffset + 1;
                                p.endPage = pageOffset + 1;
                                pageOffset += 1;
                                appendUnitRow(task, project, unit, pieceNo, new File(pdf).getName(), p, null,
                                        r.error != null ? r.error : "提交提取任务失败", null, null);
                                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                    fail(task, "AIMP 连续失败 " + consecutiveFailures + " 次，任务中止");
                                    return;
                                }
                                continue;
                            }

                            // 异步轮询：同步等待会在大页数文档上触发读取超时，这里按页观察进度
                            int realPages = 0;
                            boolean corrected = false;
                            boolean timedOut = false;
                            long deadline = System.currentTimeMillis() + ASYNC_TASK_DEADLINE_MS;
                            while (true) {
                                if (task.cancelRequested) break;
                                if (System.currentTimeMillis() > deadline) {
                                    timedOut = true;
                                    break;
                                }
                                AimpLlmClient.TaskStatusResult st = client.getTaskStatus(r.taskId);
                                if (!st.success) {
                                    if (st.error != null && st.error.startsWith("HTTP 404")) {
                                        // 任务在 AIMP 侧已不存在（如服务重启），继续轮询无意义
                                        AimpLlmClient.ExtractPageResult lost = new AimpLlmClient.ExtractPageResult();
                                        lost.error = "AIMP 任务已丢失（服务可能已重启）";
                                        r = lost;
                                        break;
                                    }
                                    // 网络抖动等瞬时错误：保持轮询，不中断整批任务
                                    sleepQuietly(ASYNC_POLL_INTERVAL_MS);
                                    continue;
                                }
                                if (st.totalPages > 0) realPages = st.totalPages;
                                if (!corrected && realPages > 1) {
                                    task.totalPages = totalBefore + realPages - 1;
                                    corrected = true;
                                }
                                task.processedPages = pagesBefore + st.processedPages;
                                double pdfRatio = realPages > 0
                                        ? Math.min(st.processedPages, realPages) / (double) realPages : 0d;
                                task.unitFraction = (k + pdfRatio) / Math.max(1, unit.pages.size());
                                task.message = realPages > 0
                                        ? "正在处理第 " + Math.min(st.processedPages + 1, realPages) + "/" + realPages + " 页： " + label
                                        : "正在解析： " + label;
                                if ("completed".equals(st.status)) {
                                    AimpLlmClient.ExtractPageResult parsed = client.parseTaskResult(st.result);
                                    parsed.pageCount = realPages > 0 ? realPages : 1;
                                    r = parsed;
                                    break;
                                }
                                if ("failed".equals(st.status) || "cancelled".equals(st.status)) {
                                    AimpLlmClient.ExtractPageResult failed = new AimpLlmClient.ExtractPageResult();
                                    failed.error = st.error != null && !st.error.isEmpty()
                                            ? st.error : "AIMP 任务" + st.status;
                                    r = failed;
                                    break;
                                }
                                sleepQuietly(ASYNC_POLL_INTERVAL_MS);
                            }
                            if (task.cancelRequested) break;

                            int donePages = realPages > 1 ? realPages : Math.max(1, r.pageCount);
                            if (!corrected && donePages > 1) task.totalPages = totalBefore + donePages - 1;
                            task.processedPages = pagesBefore + donePages;
                            task.persistProgress();
                            task.unitFraction = (k + 1) / (double) Math.max(1, unit.pages.size());
                            if (timedOut) {
                                r.success = false;
                                r.error = "等待提取结果超时（" + (ASYNC_TASK_DEADLINE_MS / 60000) + " 分钟）";
                            }
                            // 只缓存成功结果（ExtractionPageCache.save 内部已过滤 !success）
                            if (cacheKey != null) {
                                ExtractionPageCache.save(cacheKey, r);
                            }
                        }

                        if (r.success) {
                            consecutiveFailures = 0;
                            TitleSplitter.Piece p = new TitleSplitter.Piece();
                            int piecePages = Math.max(1, r.pageCount);
                            p.startPage = pageOffset + 1;
                            p.endPage = pageOffset + piecePages;
                            pageOffset += piecePages;
                            p.title = r.values.getOrDefault("title", "");
                            Map<String, String> pdfValues = filterLowConfidence(r.values, r.confidences);
                            // PDF 逐件路径与图片路径口径一致：件级最终值同样先规范化（称谓、占位符）
                            normalizePieceValues(pdfValues);
                            // 页级候选：AIMP 的 page_index 即该 PDF 内部页号，可直接用于浏览器 #page 定位
                            appendUnitRow(task, project, unit, pieceNo, new File(pdf).getName(), p,
                                    pdfValues, null, filterCandidates(r.candidates, pdfValues), null);
                        } else {
                            consecutiveFailures++;
                            task.failedPages++;
                            TitleSplitter.Piece p = new TitleSplitter.Piece();
                            p.startPage = pageOffset + 1;
                            p.endPage = pageOffset + 1;
                            pageOffset += 1;
                            appendUnitRow(task, project, unit, pieceNo, new File(pdf).getName(), p, null,
                                    r.error, null, null);
                            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                fail(task, "AIMP 连续失败 " + consecutiveFailures + " 次，任务中止");
                                return;
                            }
                        }
                    }
                } else {
                    List<String> titles = new ArrayList<>();
                    List<Map<String, String>> pageValues = new ArrayList<>();
                    List<Map<String, Double>> pageConfidences = new ArrayList<>();
                    // 逐页抽取质量（可选）：与 pageValues 对齐，供候选携带质量并确定胜出标记
                    List<Map<String, Double>> pageQualityScores = new ArrayList<>();
                    List<Map<String, List<String>>> pageQualityFlags = new ArrayList<>();
                    // 逐页页内结构特征（可选，fv1）：随候选写入 pageMap，反馈样本直接取用
                    List<Map<String, JsonNode>> pageQualityFeatures = new ArrayList<>();
                    // 逐页「本页是否被判跳过 LLM」：层2 件级完整性校验靠它区分「真缺要素」与
                    // 「当初这一页压根没送 LLM」，层3 也据此把回抽范围锁在跳过的页上
                    List<Boolean> pageSkipped = new ArrayList<>();
                    // 逐页页型（AIMP document_status.page_type）：判卷尾材料时与题名、跳过标记
                    // 联合使用——有正文的续页即便无题名也不能当卷尾材料剔除
                    List<String> pageTypes = new ArrayList<>();
                    // 逐页版面标题块数量（l0.pt label=10，与印章检测共用同一次推理）：
                    // 分件层判「件首」的强证据，与题名置信度联合使用（见 TitleSplitter.split 重载）
                    List<Integer> pageTitleRegions = new ArrayList<>();
                    // 逐页证据清单解析结果（grounding 专用，非清单页为 null）：与 unit.pages 对齐，
                    // 供分件融合层把「举证材料叠」按清单逐份定件名与边界（extraction.evidenceListSplit）
                    List<AimpLlmClient.EvidenceList> pageEvidenceLists = new ArrayList<>();
                    int unitFailedPages = 0;
                    if (isPageIndependent(task)) {
                        // 页间彼此独立（不传页间上下文）的档案按 PAGE_CONCURRENCY 路并发提交：诉讼档案
                        // 恒走此路，文书档案等其他门类在打开 extraction.documentPagesIndependent 开关后
                        // 并入此路（实验）。下游归并仍按 isLitigationArchive 走，本分支只影响"怎么抽"。
                        // 结果按页序回收后再统计，保证落行顺序与页序一致，不受完成先后影响
                        List<AimpLlmClient.ExtractPageResult> pageResults =
                                new ArrayList<>(Collections.nCopies(unit.pages.size(), null));
                        long tExtract0 = System.nanoTime();
                        if (!extractPagesConcurrently(task, client, unit, keyList, customJson, pageResults)) {
                            if (!task.cancelRequested) {
                                fail(task, "AIMP 连续失败 " + MAX_CONSECUTIVE_FAILURES + " 次，任务中止");
                            }
                            return;
                        }
                        task.tExtractMs += (System.nanoTime() - tExtract0) / 1_000_000;
                        int pageNo = 0;
                        for (AimpLlmClient.ExtractPageResult r : pageResults) {
                            pageNo++;
                            if (r == null && task.cancelRequested) break;   // 取消后未处理的页不再计数
                            boolean ok = r != null && r.success;
                            if (!ok) {
                                task.failedPages++;
                                unitFailedPages++;
                            }
                            titles.add(ok ? r.values.getOrDefault("title", "") : "");
                            pageValues.add(ok ? r.values : null);
                            pageConfidences.add(ok ? r.confidences : null);
                            pageQualityScores.add(ok ? r.qualityScores : null);
                            pageQualityFlags.add(ok ? r.qualityFlags : null);
                            pageQualityFeatures.add(ok ? r.qualityFeatures : null);
                            pageSkipped.add(ok && r.skipped);
                            pageTypes.add(ok && r.pageType != null ? r.pageType : "");
                            pageTitleRegions.add(ok ? r.titleRegionCount : 0);
                            pageEvidenceLists.add(ok ? r.evidenceList : null);
                            if (ok) task.recordPageType(unit.path, pageNo, r.pageType, r.skipped);
                            // processedPages 已在并发过程中按批累加，此处不重复计数
                        }
                    } else {
                        // 未开启页级并发的其余门类页间存在上下文依赖，保持逐页串行。上下文由前序页的识别结果派生、
                        // 且已纳入缓存键，故重启后从第 1 页起逐页命中缓存、上下文自洽重建——进度仍
                        // 从 1 起走，但已识别过的页不再调用 AIMP，等效断点续跑。
                        long tExtract0 = System.nanoTime();
                        for (int i = 0; i < unit.pages.size(); i++) {
                            waitWhilePaused(task);
                            String page = unit.pages.get(i);
                            if (task.cancelRequested) break;
                            String pageContext = buildPageContext(task, pageValues, pageConfidences);
                            String cacheKey = task.disableCache ? null
                                    : ExtractionPageCache.keyFor(page, keyList, customJson,
                                            task.archiveCategory, task.archiveSubCategory, pageContext);
                            AimpLlmClient.ExtractPageResult r =
                                    cacheKey == null ? null : ExtractionPageCache.load(cacheKey);
                            boolean fromCache = r != null;
                            if (r != null) {
                                task.message = "复用已识别结果：第 " + (i + 1) + "/" + unit.pages.size()
                                        + " 页： " + new File(page).getName();
                            } else {
                                task.message = "正在处理第 " + (i + 1) + "/" + unit.pages.size()
                                        + " 页： " + new File(page).getName();
                                r = client.extractPage(page, keyList, customJson,
                                        i + 1, unit.pages.size(), pageContext);
                                if (cacheKey != null) {
                                    ExtractionPageCache.save(cacheKey, r);
                                }
                            }
                            if (r.success) {
                                consecutiveFailures = 0;
                            } else {
                                consecutiveFailures++;
                                task.failedPages++;
                                unitFailedPages++;
                                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                    fail(task, "AIMP 连续失败 " + consecutiveFailures + " 次，任务中止");
                                    return;
                                }
                            }
                            if (r.success) {
                                recordPagePreview(task, unit, i, r, fromCache);
                            }
                            titles.add(r.success ? r.values.getOrDefault("title", "") : "");
                            pageValues.add(r.success ? r.values : null);
                            pageConfidences.add(r.success ? r.confidences : null);
                            pageQualityScores.add(r.success ? r.qualityScores : null);
                            pageQualityFlags.add(r.success ? r.qualityFlags : null);
                            pageQualityFeatures.add(r.success ? r.qualityFeatures : null);
                            pageSkipped.add(r.success && r.skipped);
                            pageTypes.add(r.success && r.pageType != null ? r.pageType : "");
                            pageTitleRegions.add(r.success ? r.titleRegionCount : 0);
                            pageEvidenceLists.add(r.success ? r.evidenceList : null);
                            if (r.success) task.recordPageType(unit.path, i + 1, r.pageType, r.skipped);
                            task.processedPages++;
                            task.persistProgress();
                            task.unitFraction = (i + 1) / (double) Math.max(1, unit.pages.size());
                        }
                        task.tExtractMs += (System.nanoTime() - tExtract0) / 1_000_000;
                    }
                    if (task.cancelRequested) break;
                    String remark = unitFailedPages > 0 ? unitFailedPages + " 页提取失败" : null;
                    if (task.template == ExtractionTemplate.BATCH_TITLE_CASE) {
                        TitleSplitter.Piece p = new TitleSplitter.Piece();
                        p.startPage = 1;
                        p.endPage = unit.pages.size();
                        p.title = firstNonEmpty(titles);
                        MergedElements merged = accumulateByConfidence(pageValues, pageConfidences, 1,
                                pageQualityScores, pageQualityFlags, pageQualityFeatures);
                        String casePieceNo = allocatePieceNumber(unit.name, usedPieceNos, lastPieceNo);
                        lastPieceNo = casePieceNo;
                        appendUnitRow(task, project, unit, casePieceNo, null, p,
                                merged.isEmpty() ? null : merged.values, remark,
                                withFileNames(merged.candidates, unit.pages), merged.winners);
                    } else {
                        // 诉讼档案：分件只在「卷内条目页」范围内进行。卷宗封面、卷内目录（卷前材料）
                        // 与备考表、证物袋、卷底（卷尾材料）都不是卷内条目——既不参与分件、也不写条目行，
                        // 但其提取到的卷级要素（案由、当事人、审级、结案方式、保管期限等）
                        // 会回填给各件，供整卷复用。
                        // 其他门类（如文书档案）保持原有的归并行为，不影响已测试通过的效果。
                        boolean litigationArchive = isLitigationArchive(task);
                        // 件内四级细分开关：下面「材料首页补抽」与「证件页责任者兜底」都只在该开关
                        // 打开时生效，关闭时与改造前逐字节一致
                        boolean fourLevelSplit = litigationArchive
                                && ExtractionConfigStore.getBoolean(
                                        "extraction.fourLevelPieceSplit", false);
                        // 分件前的页级题名只做「噪声」处理：页码/页眉角标类纯数字不是文种，
                        // 置空按续页处理。尾部括号补注**不在这里删**——「（第22次）」这类
                        // 补注带区分信息，删掉会让两页被并成一件；补注只影响输出题名，
                        // 故留到分件边界确定后再清洗（见下方 cleanPieceTitles）。
                        if (litigationArchive) {
                            for (int i = 0; i < titles.size(); i++) {
                                if (TitleSplitter.isNoiseTitle(titles.get(i))) {
                                    titles.set(i, "");
                                }
                            }
                        }
                        List<Integer> itemIndexes = litigationArchive
                                ? itemPageIndexes(unit, titles, pageSkipped, pageTypes, pageValues)
                                : allPageIndexes(unit.pages.size());
                        // 件内四级细分开启时：被判跳过的「材料首页」（题名空但版面有标题块）
                        // 补抽一次，否则件内细分拿不到这一页的文种、切点会漏。
                        if (fourLevelSplit) {
                            retryMaterialHomePages(task, client, unit, itemIndexes, pageSkipped,
                                    titles, pageValues, pageConfidences, pageQualityScores,
                                    pageQualityFlags, pageQualityFeatures, pageTypes,
                                    pageTitleRegions, keyList, customJson);
                        }
                        List<String> itemTitles = new ArrayList<>(itemIndexes.size());
                        for (int idx : itemIndexes) itemTitles.add(titles.get(idx));

                        List<TitleSplitter.Piece> pieces;
                        // 逐页当事人与「分件是否走了 grounding 降级路径」在两处分支间共用，
                        // 故提到卷级分件判断之外声明
                        List<String> itemParties = new ArrayList<>(itemIndexes.size());
                        // 对象（文书相对人）：法院制作文书的相对人，与「文种 + 当事人」共同构成
                        // 切件金标准三元组；只被规则分件与卷级 LLM 提示词消费，不落著录列
                        List<String> itemObjects = new ArrayList<>(itemIndexes.size());
                        boolean partyTitleDegraded = false;
                        if (litigationArchive && !itemIndexes.isEmpty()) {
                            // 卷级二次分件：页级题名只回答"这一页是什么"，判断"这几页是否属于同一件"
                            // 是卷级语义任务（如证据清单与其所列证据的实物页、公函与所附证件复印件），
                            // 字符串相似度无能为力。整卷提取完后交给 AIMP 用一次 LLM 定件，
                            // 答案以《人民法院诉讼文书立卷归档办法》的条项为准（一个条项 = 一件）。
                            // 服务端只做结构校验（起点从第 1 页起、严格递增、不超总页数），
                            // 不做件数或件名的语义纠正——分件粒度与人工口径的差异不视为错误。
                            // 逐页当事人 + 卷宗封面抽到的原/被告名单：身份证明类件要按当事人
                            // 分成「原告身份证明」「被告身份证明」（该办法第十四条(8)）；
                            // 名单整卷一份（只有封面页会返回），页当事人逐页对应
                            List<AimpLlmClient.PageSignal> itemSignals =
                                    new ArrayList<>(itemIndexes.size());
                            for (int idx : itemIndexes) {
                                Map<String, String> vals = idx < pageValues.size() ? pageValues.get(idx) : null;
                                itemParties.add(vals == null ? "" : partyForPiece(vals, fourLevelSplit));
                                String pageObject = vals == null ? null : trimToNull(vals.get("object"));
                                itemObjects.add(pageObject == null ? "" : pageObject);
                                AimpLlmClient.PageSignal signal = new AimpLlmClient.PageSignal();
                                Map<String, Double> conf = idx < pageConfidences.size()
                                        ? pageConfidences.get(idx) : null;
                                if (conf != null && conf.get("title") != null) {
                                    signal.titleConfidence = conf.get("title");
                                }
                                if (idx < pageTitleRegions.size()) {
                                    signal.titleRegions = pageTitleRegions.get(idx);
                                }
                                if (idx < pageSkipped.size()) {
                                    signal.skipped = pageSkipped.get(idx);
                                }
                                if (idx < pageTypes.size()) {
                                    signal.pageType = pageTypes.get(idx);
                                }
                                // 对象（文书相对人）：服务端在诉讼档案页级内部分件要素，
                                // 只随信号透传给卷级分件，不作为著录列
                                if (vals != null) {
                                    String obj = vals.get("object");
                                    if (obj != null && !obj.trim().isEmpty()) {
                                        signal.object = obj.trim();
                                    }
                                    // 文种（grounding 引擎的页级规则派生结果）：
                                    // 无抬头证照类页没有题名，只有文种能作为分件候选。
                                    // ollama 引擎的页级结果不含该键，signal.docType 保持 null，
                                    // 请求体不变。
                                    String docType = vals.get("doc_type");
                                    if (docType != null && !docType.trim().isEmpty()) {
                                        signal.docType = docType.trim();
                                    }
                                }
                                itemSignals.add(signal);
                            }
                            // 分件模式（extraction.splitMode）：
                            //   llm    —— 卷级 LLM 定边界（现状），失败回退规则；
                            //   rule   —— 只走规则（三元组 + 件首门控 + 材料级合并），不调模型；
                            //   hybrid —— 规则优先，仅当对象几乎没抽到或题名证据普遍不足时才问模型。
                            String splitMode = resolveSplitMode();
                            long tSplit0 = System.nanoTime();
                            List<TitleSplitter.Piece> rulePieces = null;
                            if (!"llm".equals(splitMode)) {
                                rulePieces = TitleSplitter.splitByMaterial(
                                        itemTitles, itemParties, itemObjects,
                                        pickByIndex(pageConfidences, itemIndexes),
                                        pickByIndex(pageTitleRegions, itemIndexes),
                                        TitleSplitter.MATERIAL_TITLE_CONFIDENCE_THRESHOLD);
                            }
                            long ruleMs = (System.nanoTime() - tSplit0) / 1_000_000;
                            task.tSplitMs += ruleMs;
                            boolean ruleOnly;
                            String decision;
                            if ("rule".equals(splitMode)) {
                                ruleOnly = true;
                                decision = "rule 模式：只走规则";
                            } else if ("llm".equals(splitMode)) {
                                ruleOnly = false;
                                decision = "llm 模式：只走模型";
                            } else {
                                String reason = hybridFallbackReason(itemIndexes, itemTitles,
                                        pageConfidences, rulePieces.size(), itemIndexes.size());
                                ruleOnly = reason == null;
                                decision = ruleOnly ? "规则可用，不调模型" : "回落模型（" + reason + "）";
                            }
                            logger.info("卷 {} 分件决策（{}）条目页 {}，对象非空 {}，规则 {} 件，"
                                            + "平均 {} 页/件，规则耗时 {} ms → {}",
                                    unit.name, splitMode, itemIndexes.size(),
                                    countNonEmpty(itemObjects),
                                    rulePieces == null ? -1 : rulePieces.size(),
                                    rulePieces == null || rulePieces.isEmpty() ? "-"
                                            : String.format("%.2f", itemIndexes.size() / (double) rulePieces.size()),
                                    ruleMs, decision);
                            if (ruleOnly) {
                                // 规则已定边界，再由 AIMP 补两项规则产物：题名规范化
                                // （纸面标题→著录名）与三级材料类别归桶。边界必须原样返回；
                                // 接口异常或件数被改动时保留规则分件结果（这两项本来就缺，
                                // 不能因后处理丢件）。
                                List<TitleSplitter.Piece> enriched = rulePieces;
                                if (rulePieces != null && !rulePieces.isEmpty()) {
                                    try {
                                        AimpLlmClient.SplitResult post = client.splitVolumePieces(
                                                itemTitles, itemParties, normalizedPartyRoles(pageValues),
                                                task.archiveCategory, task.archiveSubCategory,
                                                itemSignals, fourLevelSplit, rulePieces);
                                        if (post.success && post.pieces.size() == rulePieces.size()) {
                                            // 只回填 AIMP 真能产出的三样（规范题名 + 三级材料类别），
                                            // 其余字段（方别/当事人/卷内页号）必须保留规则分件的原值：
                                            // AIMP 看不到这些，用它的 Piece 整体替换会把这些列清空。
                                            for (int k = 0; k < rulePieces.size(); k++) {
                                                TitleSplitter.Piece origin = rulePieces.get(k);
                                                TitleSplitter.Piece tagged = post.pieces.get(k);
                                                if (tagged.title != null && !tagged.title.isEmpty()) {
                                                    origin.title = tagged.title;
                                                }
                                                // 四级题名：AIMP 按客户词表 level4_title 映射后的成品名
                                                // （题名仍是纸面）。为空时保留本地规则渲染结果。
                                                if (tagged.level4Title != null
                                                        && !tagged.level4Title.isEmpty()) {
                                                    origin.level4Title = tagged.level4Title;
                                                }
                                                origin.level3Title = tagged.level3Title;
                                                origin.level3Source = tagged.level3Source;
                                            }
                                        } else {
                                            logger.warn("卷 {} 规则分件后处理不可用（{}，返回 {} 件 / 规则 {} 件），保留规则结果",
                                                    unit.name, post.reason,
                                                    post.pieces.size(), rulePieces.size());
                                        }
                                    } catch (Exception e) {
                                        logger.warn("卷 {} 规则分件后处理调用失败（{}），保留规则结果",
                                                unit.name, e.toString());
                                    }
                                }
                                pieces = mapToVolumeIndexes(enriched, itemIndexes, unit);
                            } else {
                                long tLlm0 = System.nanoTime();
                                AimpLlmClient.SplitResult split = client.splitVolumePieces(
                                        itemTitles, itemParties, normalizedPartyRoles(pageValues),
                                        task.archiveCategory, task.archiveSubCategory,
                                        itemSignals, fourLevelSplit);
                                long llmMs = (System.nanoTime() - tLlm0) / 1_000_000;
                                task.tSplitMs += llmMs;
                                // 非生成式引擎（grounding）不提供卷级分件，会返回明确降级原因：
                                // 此时页题名里也没有方别/当事人，分件后要用规则渲染件题名
                                partyTitleDegraded = split.reason != null
                                        && split.reason.contains("grounding");
                                if (split.success && !split.pieces.isEmpty()) {
                                    // 模型在连续多页的笔录/裁判文书上会逐页切成独立件，
                                    // 结果落地前按「正文页连续性」并回一件
                                    List<TitleSplitter.Piece> merged =
                                            TitleSplitter.mergeBodyPieces(split.pieces,
                                                    itemParties, itemObjects);
                                    if (merged.size() != split.pieces.size()) {
                                        logger.info("卷 {} 模型分件结果正文页后处理合并 {} → {} 件（{} ms）",
                                                unit.name, split.pieces.size(), merged.size(), llmMs);
                                    } else {
                                        logger.info("卷 {} 卷级分件成功（{} 件，{} ms）",
                                                unit.name, merged.size(), llmMs);
                                    }
                                    pieces = mapToVolumeIndexes(merged, itemIndexes, unit);
                                } else {
                                    logger.warn("卷 {} 卷级分件不可用（{}，{} ms），回退字符串相似度分件",
                                            unit.name, split.reason, llmMs);
                                    if (rulePieces == null) {
                                        rulePieces = TitleSplitter.splitByMaterial(
                                                itemTitles, itemParties, itemObjects,
                                                pickByIndex(pageConfidences, itemIndexes),
                                                pickByIndex(pageTitleRegions, itemIndexes),
                                                TitleSplitter.MATERIAL_TITLE_CONFIDENCE_THRESHOLD);
                                    }
                                    // 四级口径（件内每份材料一件）：(文种, 当事人, 对象) 变化即切。
                                    // 仅在该开关打开时启用；关闭时与改造前逐字节一致。
                                    pieces = mapToVolumeIndexes(fourLevelSplit
                                            ? rulePieces
                                            : TitleSplitter.split(itemTitles,
                                                    TitleSplitter.DEFAULT_SIMILARITY_THRESHOLD, true),
                                            itemIndexes, unit);
                                }
                            }
                        } else if (litigationArchive) {
                            // 整卷都被判为非条目页（异常输入）：退回按全部页分件，保证仍有输出
                            logger.warn("卷 {} 未识别出卷内条目页，改按全部页分件", unit.name);
                            pieces = TitleSplitter.split(
                                    titles, TitleSplitter.DEFAULT_SIMILARITY_THRESHOLD, true);
                        } else {
                            // 文书档案：题名相似度分件，再以「高置信度题名 + 版面标题块」双重证据
                            // 作为件首的必要条件——模型在正文续页上编造的幻觉题名（正文句、签字栏
                            // 标签等）置信度偏低且页面无版面标题块，据此不再被误切成新件
                            pieces = TitleSplitter.split(
                                    titles, TitleSplitter.DEFAULT_SIMILARITY_THRESHOLD, false,
                                    pageConfidences, pageTitleRegions, TITLE_START_CONFIDENCE);
                        }
                        // 分件（卷级 LLM 或字符串相似度）只按件首/件末给出区间，可能漏掉末尾或
                        // 中间的条目页（实测 SD01-2025-M1-5273 末件停在 0029，0030 的笔录续页
                        // 无人认领）。把条目页集合里未被任何件覆盖的页并入其前一件：这些页本就
                        // 在卷内条目范围内，漏掉只会让页既不进条目、又拿不到件级归并。
                        if (litigationArchive && !itemIndexes.isEmpty()) {
                            appendUncoveredItemPages(pieces, itemIndexes, unit);
                            // 页级文种变化点切开：grounding 降级为规则分件时只按题名相似度，
                            // 无抬头证照页（结婚证/身份证/营业执照…）题名为空，会与前后同类页
                            // 并成一件（实测 AH01 结婚证被并进居民身份证）。这里按 doc_type
                            // 变化插边界，切出的新件题名留空，由下面的 applyDocTypeTitles 用文种补齐。
                            splitPiecesAtDocTypeChanges(pieces, itemIndexes, pageValues, pageTypes, titles, unit);
                            // 件题名按编目口径清洗（只动尾部：纯数字角标、尾部括号补注）。
                            // 此时分件边界已定，清洗只改输出题名，不再回头影响并件判断。
                            cleanPieceTitles(pieces);
                            // 件名按页级文种补强：纸面题名常是残片（「陆拾」「存款」「账号」
                            // 「卷内目录」），文种是规则派生的完整类别。只在件首页 doc_type 有
                            // 具体值时替换；ollama 引擎不返回 doc_type，此处不改动任何既有件名。
                            applyDocTypeTitles(pieces, unit, itemIndexes, pageValues);
                            // 规则渲染件题名：grounding 降级分件后，件名由「封面名单 + 页级责任者」
                            // 补方别/当事人（{@link PartyTitleComposer}），不依赖模型在题名里写人名；
                            // 生成式引擎分件成功时保持模型题名不变（既有基线逐字节一致）。
                            if (partyTitleDegraded) {
                                // grounding 只回原文标题，纸面简写（民事诉状/传票/庭审判笔录…）
                                // 须按编目规范名改写；map 与 AIMP _COURT_TITLE_CANON 同口径。
                                // 只在降级路径执行，生成式引擎的件题名保持逐字节不变。
                                canonicalizePieceTitles(pieces, majorityTrialLevel(pageValues));
                                composePartyTitles(pieces, unit, itemIndexes, itemParties,
                                        firstPartyRoles(pageValues));
                            }
                            // 证照卡面栏位（「持证人 吴敏」）不是可输出题名：件首页 doc_type
                            // 缺失或 AIMP 已按别名给出规范文种时（level4Title=结婚证），
                            // 题名以规范文种为准，避免「持证人」落到结果表。
                            applyFormFieldTitles(pieces);
                        }
                        // 证据清单引导的「举证材料叠」分件（grounding 专用，默认关闭）：
                        // 清单给出「证据名称 + 页数」，与页级 title/doc_type 比对来校正顺序与边界；
                        // 门控不通过（页数不闭合/既有件跨界/对齐分过低）时原样保留，零劣化。
                        if (litigationArchive && ExtractionConfigStore.getBoolean(
                                "extraction.evidenceListSplit", false)) {
                            pieces = applyEvidenceListSplit(pieces, unit, pageEvidenceLists, titles, pageValues);
                        }

                        // 审级取卷级多数票：上诉需附一审判决书、上诉案件移送函等前审材料，
                        // 卷内会同时出现两类案号，逐页推断会被前审材料拉成"一审"
                        String volumeTrialLevel = litigationArchive ? majorityTrialLevel(pageValues) : null;
                        // 卷内出现二审法院程序文书（题名含「二审」）时，本案审级只能是二审
                        // ——前审材料再多也不改变；上诉状/移送书一审卷也可能有，不作证据
                        if (litigationArchive) {
                            String proceduralLevel = proceduralTrialLevel(pieceTitles(pieces));
                            if (proceduralLevel != null) {
                                volumeTrialLevel = proceduralLevel;
                            } else if (volumeTrialLevel == null) {
                                // 页级审级来自案号代字（民初/民终），grounding 链路常抽不到文号，
                                // 卷级审级会整体缺失（实测 2158 一审卷审级为空、0287 二审卷正常）。
                                // 一审立案三件套只由一审法院制作，缺二审证据时据此补「一审」。
                                volumeTrialLevel = firstInstanceTrialLevel(pieceTitles(pieces));
                            }
                        }
                        if (logger.isInfoEnabled()) {
                            StringBuilder sb = new StringBuilder();
                            for (TitleSplitter.Piece p : pieces) {
                                sb.append(String.format("[%s]%s ", p.pageRangeLabel(),
                                        p.title == null || p.title.isEmpty() ? "(无题名)" : p.title));
                            }
                            logger.info("卷 {} 分件结果（{} 件，页号为卷内页号）: {}",
                                    unit.name, pieces.size(), sb.toString());
                        }
                        // 层2 + 层3：件边界已定，先按件体检必需要素，再对「缺要素的件里那些被判跳过
                        // 的页」定向回抽。判页是概率决策，这一步是它的兜底——不依赖分类器准确率，
                        // 只看件级产出是否真的缺了必需要素。回抽结果直接写回 titles/pageValues，
                        // 后面的按件合并与卷级回填都能吃到（故必须放在它们之前）。
                        if (litigationArchive) {
                            long tBack0 = System.nanoTime();
                            runPieceBacktrack(task, client, unit, pieces, pageSkipped, titles,
                                    pageValues, pageConfidences, pageQualityScores, pageQualityFlags,
                                    pageQualityFeatures, keyList, customJson);
                            task.tBacktrackMs += (System.nanoTime() - tBack0) / 1_000_000;
                        }
                        Map<String, String> volumeLevelValues = new LinkedHashMap<>();
                        // 卷级要素的候选页：回填取值时必须一并回填，否则单元格有值却找不到
                        // 「取值 → 所在页」的对应关系（前端点击无法定位到封面页）
                        Map<String, List<AimpLlmClient.ElementCandidate>> volumeLevelCandidates =
                                new LinkedHashMap<>();
                        if (litigationArchive) {
                            // 未被任何件覆盖的页即卷宗封面、卷内目录、备考表、证物袋、卷底。
                            // 它们不写条目行，但其提取到的**卷级要素**要回填给各件，供整卷复用。
                            // 只回填卷级要素（案由/当事人/审级/结案方式/保管期限/密级/开放状态，
                            // 见 ExtractionTemplate.VOLUME_LEVEL_ELEMENT_KEYS）：题名、成文日期、
                            // 责任者、文号都是**件级属性**，绝不能回填——题名回填会让单元格定位到
                            // 备考表页（实测 JZ07-2024-M2-0158/0241）；成文日期回填则会把备考表、
                            // 卷底上的日期灌给件内日期缺失的件（实测备考表 0059.jpg 的 20240425
                            // 被灌进 9 个件，卷级起止时间随之被拉成 20231020/20240606）。
                            boolean[] covered = new boolean[unit.pages.size()];
                            for (TitleSplitter.Piece p : pieces) {
                                for (int i = p.startPage - 1; i < p.endPage && i < covered.length; i++) {
                                    covered[i] = true;
                                }
                            }
                            for (int i = 0; i < unit.pages.size(); i++) {
                                if (covered[i] || pageValues.get(i) == null) continue;
                                MergedElements merged = accumulateByConfidence(
                                        Collections.singletonList(pageValues.get(i)),
                                        Collections.singletonList(pageConfidences.get(i)), i + 1,
                                        Collections.singletonList(pageQualityScores.get(i)),
                                        Collections.singletonList(pageQualityFlags.get(i)),
                                        Collections.singletonList(pageQualityFeatures.get(i)));
                                merged.values.forEach((key, value) -> {
                                    if (ExtractionTemplate.isVolumeLevelElement(key)) {
                                        volumeLevelValues.put(key, value);
                                    }
                                });
                                merged.candidates.forEach((key, list) -> {
                                    if (ExtractionTemplate.isVolumeLevelElement(key)) {
                                        volumeLevelCandidates.putIfAbsent(key, list);
                                    }
                                });
                            }
                        }
                        int pieceNo = 1;
                        long tRow0 = System.nanoTime();
                        // 卷级当事人名单：件级责任者按它补 OCR 漏字（整卷口径，循环外算一次）
                        List<String> volumePartyRoster = collectPartyRoster(pageValues);
                        for (TitleSplitter.Piece p : pieces) {
                            List<Map<String, String>> pieceValues =
                                    pageValues.subList(p.startPage - 1, p.endPage);
                            MergedElements merged = accumulateByConfidence(pieceValues,
                                    pageConfidences.subList(p.startPage - 1, p.endPage), p.startPage,
                                    pageQualityScores.subList(p.startPage - 1, p.endPage),
                                    pageQualityFlags.subList(p.startPage - 1, p.endPage),
                                    pageQualityFeatures.subList(p.startPage - 1, p.endPage));
                            Map<String, String> rowValues = merged.isEmpty()
                                    ? null : new LinkedHashMap<>(merged.values);
                            if (volumeTrialLevel != null || !volumeLevelValues.isEmpty()) {
                                if (rowValues == null) rowValues = new LinkedHashMap<>();
                                for (Map.Entry<String, String> e : volumeLevelValues.entrySet()) {
                                    rowValues.putIfAbsent(e.getKey(), e.getValue());
                                }
                                if (volumeTrialLevel != null) {
                                    rowValues.put("shenji", volumeTrialLevel);
                                }
                            }
                            // 件级取值权威：件首页的 题名/文号/责任者 是件的身份属性，跨页择优在
                            // 并列时可能取到串入的取值（续页照抄前一页文号），此处以件首页实际取值纠正
                            rowValues = applyPieceStartAuthority(rowValues,
                                    p.startPage - 1 < pageValues.size() ? pageValues.get(p.startPage - 1) : null);
                            // 件级最终值：要素先在本级规范化，卷内列与卷级汇总共用同一份值
                            normalizePieceValues(rowValues);
                            // 责任者 OCR 漏字按卷级当事人名单纠错（「岳崇」→「岳崇山」）；
                            // 机关/公司名与名单内的合法近名不动（见 alignResponsibleParty）
                            if (rowValues != null) {
                                rowValues.put("responsible_party",
                                        alignResponsibleParty(rowValues.get("responsible_party"),
                                                volumePartyRoster));
                            }
                            // 候选页与单元格取值保持一致：带上本件自己的候选，再补上回填进来的卷级要素候选
                            Map<String, List<AimpLlmClient.ElementCandidate>> rowCandidates =
                                    new LinkedHashMap<>(merged.candidates);
                            volumeLevelCandidates.forEach(rowCandidates::putIfAbsent);
                            appendUnitRow(task, project, unit, String.format("%03d", pieceNo), null, p,
                                    rowValues, remark,
                                    withFileNames(rowCandidates, unit.pages), merged.winners);
                            pieceNo++;
                        }
                        task.tMergeMs += (System.nanoTime() - tRow0) / 1_000_000;
                    }
                }
                // 整卷跑完（卷内行 + 卷级行都已写入并落盘）→ 登记为已完成，重启续跑可直接跳过。
                // 登记放在落盘之后：登记表说「这卷已完成」时，项目里必定已有这卷的完整结果。
                saveProject(task);
                task.completedUnits.add(unit.name);
                task.persistCompletedUnits();
            }
            if (task.cancelRequested && !STATUS_FAILED.equals(task.status)) {
                task.status = STATUS_CANCELLED;
                task.message = "已取消";
            } else if (!STATUS_FAILED.equals(task.status)) {
                task.status = STATUS_COMPLETED;
                task.message = "提取完成";
            }
            // 终态写回登记表，控制台重启后仍能看到最终状态
            ExtractionTaskRegistry.updateStatus(task.projectId, task.status, task.message);
            long tSave0 = System.nanoTime();
            flushPageMap(task);
            saveProject(task);
            task.tSaveMs += (System.nanoTime() - tSave0) / 1_000_000;
        } catch (Exception e) {
            logger.error("Batch extraction failed", e);
            fail(task, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /**
     * 把一页的识别结果记入页级预览，取题名与当事人（已过滤低置信度取值，避免把幻觉显示出来）。
     * 件级行要等整卷抽完并分件后才写，长卷期间这就是用户唯一能看到的内容。
     *
     * @param cached 本页结果是否复用自页级缓存（续跑时前面若干页属「历史」，前端一次性铺开、
     *               不按新页的平均识别耗时逐条揭示）。
     */
    private static void recordPagePreview(Task task, UnitScanner.Volume unit, int pageIndex,
                                          AimpLlmClient.ExtractPageResult r, boolean cached) {
        // 副本 + 件级同款规范化：预览也不显示「原告XXX」这类占位值
        Map<String, String> values = new LinkedHashMap<>(filterLowConfidence(r.values, r.confidences));
        normalizePieceValues(values);
        task.recordPagePreview(pageIndex + 1, new File(unit.pages.get(pageIndex)).getName(),
                values, cached);
    }

    /**
     * 层3 定向回溯补抽：对件级完整性校验判定「缺必需要素」的件，回抽其区间内当初被判跳过的页。
     *
     * <p>跳页是概率决策，天然可能误判；这一步是它的兜底——不依赖分类器准确率，只看件级产出是否
     * 真的缺了必需要素。回抽带 {@code force_extract}，服务端不会再把同一页判成可跳页。回抽结果
     * 原地写回 titles/pageValues/pageConfidences，后续按件合并即可吃到。
     *
     * <p>服务端体检不可用时静默跳过：它只负责"跳页的兜底"，不该影响正常出结果。
     */
    private void runPieceBacktrack(Task task, AimpLlmClient client, UnitScanner.Volume unit,
                                   List<TitleSplitter.Piece> pieces, List<Boolean> pageSkipped,
                                   List<String> titles, List<Map<String, String>> pageValues,
                                   List<Map<String, Double>> pageConfidences,
                                   List<Map<String, Double>> pageQualityScores,
                                   List<Map<String, List<String>>> pageQualityFlags,
                                   List<Map<String, JsonNode>> pageQualityFeatures,
                                   String keyList, String customJson) {
        AimpLlmClient.PieceIntegrityResult integrity =
                client.pieceIntegrity(pieces, pageSkipped, pageValues, null, null);
        if (!integrity.success) {
            logger.warn("卷 {} 件级完整性校验不可用（{}），跳过层3 回溯", unit.name, integrity.reason);
            return;
        }
        if (integrity.retryPageCount == 0) {
            logger.info("卷 {} 件级完整性：{} 件均无缺失要素，无需回溯",
                    unit.name, integrity.dashboard.size());
            return;
        }
        // 可疑件明细必须落日志：跳页到底有没有让要素变少，靠它一眼看出是哪件缺什么
        for (AimpLlmClient.PieceIntegrityItem item : integrity.dashboard) {
            if (!item.suspect) continue;
            logger.info("卷 {} 可疑件 {}-{}「{}」缺 {}，回抽页 {}",
                    unit.name, item.start, item.end,
                    item.title.isEmpty() ? "(无题名)" : item.title,
                    item.missing, item.retryPages);
        }
        // 升序 + 去重：同一页即使被多个件列为候选也只抽一次
        TreeSet<Integer> retryPages = new TreeSet<>();
        for (AimpLlmClient.PieceIntegrityItem item : integrity.dashboard) {
            retryPages.addAll(item.retryPages);
        }
        // 回抽并发：候选页彼此独立，串行会按「页数 × 单页 LLM 耗时」线性叠加
        // （单页 decode 现约 19s，一次回抽十几页就多出好几分钟）。按 PAGE_CONCURRENCY 路并发，
        // 结果仍按候选页升序回收后再统一写回，保证写回顺序确定。
        List<Integer> pages = new ArrayList<>(retryPages);
        int recovered = 0;
        if (pages.isEmpty()) {
            logger.info("卷 {} 层3 回溯补抽：候选 0 页，成功 0 页", unit.name);
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(PAGE_CONCURRENCY, pages.size()), r -> {
                    Thread t = new Thread(r, "aimp-piece-backtrack");
                    t.setDaemon(true);
                    return t;
                });
        try {
            List<Future<AimpLlmClient.ExtractPageResult>> futures = new ArrayList<>(pages.size());
            for (int page : pages) {
                final int pageNo = page;
                futures.add(pool.submit(() -> client.extractPage(
                        unit.pages.get(pageNo - 1), keyList, customJson,
                        pageNo, unit.pages.size(), null, true)));
            }
            for (int i = 0; i < pages.size(); i++) {
                if (task.cancelRequested) break;
                int page = pages.get(i);
                int idx = page - 1;
                if (idx < 0 || idx >= unit.pages.size() || idx >= titles.size()) continue;
                AimpLlmClient.ExtractPageResult r;
                try {
                    r = futures.get(i).get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException ee) {
                    logger.warn("卷 {} 第 {} 页回溯补抽异常", unit.name, page, ee.getCause());
                    continue;
                }
                if (r == null || !r.success) {
                    logger.warn("卷 {} 第 {} 页回溯补抽失败：{}", unit.name, page,
                            r == null ? "无结果" : r.error);
                    continue;
                }
                // 回溯补抽的题名同样只做噪声处理（纯数字角标按续页）
                String retryTitle = r.values.getOrDefault("title", "");
                titles.set(idx, TitleSplitter.isNoiseTitle(retryTitle) ? "" : retryTitle);
                pageValues.set(idx, r.values);
                pageConfidences.set(idx, r.confidences);
                // 质量列表与 pageValues 严格对齐：漏写会让后续按页索引取到别的页的质量
                if (idx < pageQualityScores.size()) pageQualityScores.set(idx, r.qualityScores);
                if (idx < pageQualityFlags.size()) pageQualityFlags.set(idx, r.qualityFlags);
                if (idx < pageQualityFeatures.size()) pageQualityFeatures.set(idx, r.qualityFeatures);
                if (idx < pageSkipped.size()) pageSkipped.set(idx, false);
                recordPagePreview(task, unit, idx, r, false);
                task.recordPageType(unit.path, page, r.pageType, r.skipped);
                recovered++;
            }
        } finally {
            pool.shutdownNow();
        }
        logger.info("卷 {} 层3 回溯补抽：候选 {} 页，成功 {} 页",
                unit.name, retryPages.size(), recovered);
    }

    /**
     * 件内四级细分的补抽：卷内条目页里「被判跳过、题名为空、但版面检出了标题块」的页，
     * 很可能是某份材料的首页（表格式证据、回单汇总表等被判成可跳页）。这类页缺题名时
     * 件内细分无法据文种切分，故带 {@code force_extract} 补抽一次，只补这一次。
     *
     * <p>候选页彼此独立，按 PAGE_CONCURRENCY 并发；结果按页序写回，保持与原逐页结果对齐。
     */
    private void retryMaterialHomePages(Task task, AimpLlmClient client, UnitScanner.Volume unit,
                                        List<Integer> itemIndexes, List<Boolean> pageSkipped,
                                        List<String> titles, List<Map<String, String>> pageValues,
                                        List<Map<String, Double>> pageConfidences,
                                        List<Map<String, Double>> pageQualityScores,
                                        List<Map<String, List<String>>> pageQualityFlags,
                                        List<Map<String, JsonNode>> pageQualityFeatures,
                                        List<String> pageTypes, List<Integer> pageTitleRegions,
                                        String keyList, String customJson) {
        List<Integer> candidates = new ArrayList<>();
        for (int idx : itemIndexes) {
            if (idx < 0 || idx >= titles.size()) continue;
            boolean skipped = idx < pageSkipped.size() && Boolean.TRUE.equals(pageSkipped.get(idx));
            boolean blankTitle = titles.get(idx) == null || titles.get(idx).trim().isEmpty();
            int regions = idx < pageTitleRegions.size() ? pageTitleRegions.get(idx) : 0;
            if (skipped && blankTitle && regions > 0) {
                candidates.add(idx);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        List<String> pageLabels = new ArrayList<>(candidates.size());
        for (int idx : candidates) pageLabels.add(String.valueOf(idx + 1));
        logger.info("卷 {} 件内四级细分：补抽材料首页 {} 页 {}", unit.name, candidates.size(), pageLabels);

        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(PAGE_CONCURRENCY, candidates.size()), r -> {
                    Thread t = new Thread(r, "aimp-material-home-retry");
                    t.setDaemon(true);
                    return t;
                });
        int recovered = 0;
        try {
            List<Future<AimpLlmClient.ExtractPageResult>> futures = new ArrayList<>(candidates.size());
            for (int idx : candidates) {
                final int pageNo = idx + 1;
                futures.add(pool.submit(() -> client.extractPage(
                        unit.pages.get(pageNo - 1), keyList, customJson,
                        pageNo, unit.pages.size(), null, true)));
            }
            for (int i = 0; i < candidates.size(); i++) {
                if (task.cancelRequested) break;
                int idx = candidates.get(i);
                AimpLlmClient.ExtractPageResult r;
                try {
                    r = futures.get(i).get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException ee) {
                    logger.warn("卷 {} 第 {} 页材料首页补抽异常", unit.name, idx + 1, ee.getCause());
                    continue;
                }
                if (r == null || !r.success) {
                    logger.warn("卷 {} 第 {} 页材料首页补抽失败：{}", unit.name, idx + 1,
                            r == null ? "无结果" : r.error);
                    continue;
                }
                String title = r.values.getOrDefault("title", "");
                // 材料首页补抽只做噪声处理（纯数字角标按续页）；尾部括号补注留到
                // 分件边界确定后由 cleanPieceTitles 统一清洗，避免影响并件判断
                if (TitleSplitter.isNoiseTitle(title)) {
                    continue;
                }
                if (title == null || title.trim().isEmpty()) {
                    continue;
                }
                titles.set(idx, title);
                pageValues.set(idx, r.values);
                pageConfidences.set(idx, r.confidences);
                if (idx < pageQualityScores.size()) pageQualityScores.set(idx, r.qualityScores);
                if (idx < pageQualityFlags.size()) pageQualityFlags.set(idx, r.qualityFlags);
                if (idx < pageQualityFeatures.size()) pageQualityFeatures.set(idx, r.qualityFeatures);
                if (idx < pageSkipped.size()) pageSkipped.set(idx, false);
                if (idx < pageTypes.size()) pageTypes.set(idx, r.pageType == null ? "" : r.pageType);
                if (idx < pageTitleRegions.size()) pageTitleRegions.set(idx, r.titleRegionCount);
                recordPagePreview(task, unit, idx, r, false);
                task.recordPageType(unit.path, idx + 1, r.pageType, r.skipped);
                recovered++;
            }
        } finally {
            pool.shutdownNow();
        }
        logger.info("卷 {} 件内四级细分：材料首页补抽成功 {} / {} 页",
                unit.name, recovered, candidates.size());
    }

    /** 滑动窗口下的一次页级提取结果：带上页下标，因为完成顺序与页序无关。 */
    private static final class PageOutcome {
        final int index;
        final AimpLlmClient.ExtractPageResult result;
        /** 本页结果是否复用自页级缓存：续跑时该页属「历史」，预览要一次性铺开而非逐条揭示 */
        final boolean cached;

        PageOutcome(int index, AimpLlmClient.ExtractPageResult result, boolean cached) {
            this.index = index;
            this.result = result;
            this.cached = cached;
        }
    }

    /**
     * 单页提取任务：页间无依赖，不传已提取信息（previousExtractions 传 null）。
     *
     * 断点续跑：本路径（诉讼档案按页并发、无页间上下文）的页级结果会落到本地页级缓存，
     * 命中即直接复用、不再调 AIMP —— 于是暂停恢复 / 停止后重启 / 崩溃重启 / 就地重跑
     * 都能从中断的页继续，已识别过的页不重做。用户勾了「禁用缓存」时强制重新识别。
     */
    private Callable<PageOutcome> pageExtractTask(AimpLlmClient client, Task task, UnitScanner.Volume unit,
                                                  String keyList, String customJson, int index) {
        final String pagePath = unit.pages.get(index);
        final int pageNo = index + 1;
        final int total = unit.pages.size();
        final String cacheKey = task.disableCache ? null
                : ExtractionPageCache.keyFor(pagePath, keyList, customJson,
                        task.archiveCategory, task.archiveSubCategory, null);
        return () -> {
            try {
                if (cacheKey != null) {
                    AimpLlmClient.ExtractPageResult cached = ExtractionPageCache.load(cacheKey);
                    if (cached != null) {
                        return new PageOutcome(index, cached, true);
                    }
                }
                AimpLlmClient.ExtractPageResult result = client.extractPage(pagePath, keyList, customJson,
                        pageNo, total, null);
                if (cacheKey != null) {
                    ExtractionPageCache.save(cacheKey, result);
                }
                return new PageOutcome(index, result, false);
            } catch (Exception e) {
                logger.warn("第 {} 页提取异常", pageNo, e);
                return new PageOutcome(index, null, false);
            }
        };
    }

    /**
     * 诉讼档案按 {@link #PAGE_CONCURRENCY} 路并发调用 AIMP：滑动窗口（见方法内的说明），
     * 结果按页序写入 results，保证落行顺序与页序一致、不受完成先后影响。
     * 仅在页间无依赖时使用（诉讼档案不传页间上下文）。
     *
     * @return false 表示出现连续失败应中止本任务；用户取消时返回 true
     */
    private boolean extractPagesConcurrently(Task task, AimpLlmClient client, UnitScanner.Volume unit,
                                             String keyList, String customJson,
                                             List<AimpLlmClient.ExtractPageResult> results) {
        int total = unit.pages.size();
        if (total <= 0) {
            return true;
        }
        // 本卷实际并发度：诉讼档案取配置值，其余门类为 1（串行，页间有上下文）
        int window = Math.max(1, task.pageConcurrency);
        // 滑动窗口：始终维持 window 个请求在途，完成一页立刻补下一页，不再等整批返回。
        // 旧实现"每 window 页一批、批满才发下一批"：批里只要有跳过页（毫秒级返回）
        // 或长尾页，窗口就空转——跳过页占用批位却不产出，长尾页让同批其余槽位闲置。
        // 6 卷实测跳过率 15.8%（61/386），批屏障约浪费一成五的吞吐。
        ExecutorService pool = Executors.newFixedThreadPool(window, r -> {
            Thread t = new Thread(r, "aimp-page-extract");
            t.setDaemon(true);
            return t;
        });
        try {
            CompletionService<PageOutcome> completion = new ExecutorCompletionService<>(pool);
            int next = 0;               // 下一个待提交的页下标
            int inFlight = 0;           // 在途请求数
            int done = 0;               // 已回收页数
            int consecutiveFailures = 0;
            // 计时口径不变：每回收 window 页记一次「该窗口墙钟 ÷ 其中真正推理的页数」
            long markTime = System.currentTimeMillis();
            int inferredInWindow = 0;
            int completedInWindow = 0;
            task.message = "已完成 0 / " + total + " 页";
            while (next < total || inFlight > 0) {
                // 暂停时不再提交新页，等在途页跑完后原地等待
                waitWhilePaused(task);
                while (next < total && inFlight < window) {
                    completion.submit(pageExtractTask(client, task, unit, keyList, customJson, next));
                    next++;
                    inFlight++;
                }
                if (task.cancelRequested) return true;
                if (inFlight == 0) break;
                PageOutcome outcome;
                try {
                    outcome = completion.take().get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return true;
                } catch (ExecutionException ee) {
                    logger.warn("页级提取任务失败", ee.getCause());
                    outcome = null;
                }
                inFlight--;
                done++;
                AimpLlmClient.ExtractPageResult r = outcome == null ? null : outcome.result;
                if (outcome != null) {
                    results.set(outcome.index, r);
                    if (r != null && r.success) {
                        // 回收一页就记一条预览，前端轮询即可看到最新识别结果，不必等整卷
                        recordPagePreview(task, unit, outcome.index, r, outcome.cached);
                        if (!r.skipped) inferredInWindow++;
                    }
                }
                consecutiveFailures = (r != null && r.success) ? 0 : consecutiveFailures + 1;
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    return false;
                }
                completedInWindow++;
                task.processedPages++;
                task.persistProgress();
                task.unitFraction = done / (double) Math.max(1, total);
                task.message = "已完成 " + done + " / " + total + " 页";
                if (completedInWindow >= window) {
                    task.recordPageTiming(System.currentTimeMillis() - markTime, inferredInWindow);
                    markTime = System.currentTimeMillis();
                    inferredInWindow = 0;
                    completedInWindow = 0;
                }
            }
            return true;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 页间上下文：页间彼此独立的档案（诉讼档案恒如此，以及显式打开
     * extraction.documentPagesIndependent 开关后的其他门类）不传，其余门类沿用逐页累积。
     *
     * 诉讼档案卷宗页序固定（卷宗封面→卷内目录→各件文书→卷底），卷级要素（案由、当事人、
     * 审级、结案方式、保管期限等）由封面页提取后回填到各件，各件只需按本页内容提取。
     * 实测保留封面页上下文时，模型会把封面页的卷级要素在每一页复述一遍（连 OCR 仅十余字符的
     * 空白页也会输出"维持原判""永久"），既浪费输出 token 又污染数据，因此改为完全不传。
     * 页间也因此彼此独立，为按页并发提交留出空间。
     *
     * 文书档案等既有场景默认保持原行为（逐页串行 + 传前序页要素），只有打开开关才并入
     * 无上下文路径——该开关正是为验证"文书档案能否不传上下文而保住提取质量"而设。
     */
    private String buildPageContext(Task task, List<Map<String, String>> pageValues,
                                    List<Map<String, Double>> pageConfidences) {
        if (isPageIndependent(task)) {
            return null;
        }
        return buildPreviousExtractions(pageValues, pageConfidences);
    }

    /**
     * 卷尾无题名页的兜底上限。卷尾不计页材料共 3 类（备考表、证物袋、卷底），故取 3：
     * 结尾连续无题名的页数若超过它，说明不是卷尾材料而是某份长文书的正文续页，不做剔除。
     */
    private static final int MAX_TRAILING_BLANK_PAGES = 3;

    /**
     * 卷宗封面、卷内目录、卷内备考表、卷底等：按《人民法院诉讼档案管理办法》（法〔2013〕283号）
     * 第十九条「卷宗封面、卷内目录、备考表、证物袋、封底不编页号」，它们属案卷装订件而非卷内文件，
     * 不列入条目。著录过程照常进行——其提取到的卷级要素会回填给各件——但不写入表格行。
     */

    private static final Set<String> NON_ITEM_TITLES = new HashSet<>(Arrays.asList(
            "卷宗封面", "案卷封面", "卷内目录", "卷内备考表", "备考表",
            "证物袋", "卷底", "封底", "空白封底"));

    /**
     * 卷尾/卷首结构页的题名关键词：模型照录纸面标题时常带字间距、括注或补充说明
     * （「证 物 袋」「备 考 表（本卷）」「卷内备考表」），逐字比对会漏判，
     * 卷尾三页因而整段并入末件。这里改按关键词包含判定。
     */
    private static final String[] NON_ITEM_KEYWORDS = {
            "备考表", "证物袋", "卷底", "封底", "卷宗封面", "案卷封面", "卷内目录"};

    /** 页级 doc_type 判为卷宗结构页（封面/封底/卷内目录/备考表/证物袋/卷底）。 */
    private static boolean isNonItemDocType(List<Map<String, String>> pageValues, int index) {
        if (pageValues == null || index < 0 || index >= pageValues.size()) return false;
        Map<String, String> vals = pageValues.get(index);
        if (vals == null) return false;
        return isNonItemPiece(vals.get("doc_type"));
    }

    private static boolean isNonItemPiece(String title) {
        if (title == null) {
            return false;
        }
        String text = title.trim();
        if (NON_ITEM_TITLES.contains(text)) {
            return true;
        }
        // 去掉空白（含全角空格）与括号后比对，兼容纸面的字间距与括注写法
        String compact = text.replaceAll("[\\s\\u3000]", "")
                .replaceAll("[（）()【】\\[\\]]", "");
        if (NON_ITEM_TITLES.contains(compact)) {
            return true;
        }
        for (String keyword : NON_ITEM_KEYWORDS) {
            if (compact.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 「卷内条目页」在 {@code unit.pages} 中的下标（0 起）。
     *
     * 诉讼档案里有两类页不属于卷内条目，必须排除在分件之外——否则会把"卷宗封面""卷内目录"
     * 当成件，并让后续页序整体错位：
     * 1) 卷前材料：卷宗封面、卷内目录，文件名形如 0000-NN（不计卷内页号）；
     * 2) 卷尾材料：备考表、证物袋、卷底，排在卷末、不列入条目。
     * 本卷文件名若都是普通命名（解析不出卷内页号），则只按题名排除，行为与改造前一致。
     */
    static List<Integer> itemPageIndexes(UnitScanner.Volume unit, List<String> titles,
                                         List<Boolean> pageSkipped, List<String> pageTypes,
                                         List<Map<String, String>> pageValues) {
        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < unit.pages.size(); i++) {
            if (unit.numberedPages && i < unit.pageNos.size() && unit.pageNos.get(i) == null) continue;
            if (i < titles.size() && isNonItemPiece(titles.get(i))) continue;
            // 页级题名常读不出结构页（封面只印「人民法院／民事卷宗／正卷」，或整页无标题），
            // 但 grounding 派生的 doc_type 能判成「卷宗封面/封底/卷内目录/备考表」。
            // 只看 title 时封面页会漏排，被并入下一件（AH01 实测封面并进「民事起诉状」）。
            if (isNonItemDocType(pageValues, i)) continue;
            indexes.add(i);
        }
        if (indexes.size() <= 1) return indexes;

        // 卷尾不计页材料（备考表、证物袋、卷底）在扫描件里常是空白页或纯表格页，识别不出题名，
        // 只按题名拦不住，会整段并入最后一件——实测 JZ07-2024-M2-0158 的"退卷函回执"件被撑到
        // 4 页，而它的真身只有"退卷函稿 + 退卷函回执"2 页。故按位置兜底：把结尾处连续的、
        // **本身没有正文内容**的无题名页判为卷尾材料。
        //
        // 只看"无题名"会误伤末件的正文续页/落款页：实测 SD01-2025-M1-5273 的末件"庭审笔录"
        // 第 2 页（0030.jpg）无题名但有正文（AIMP 判为 content_page、未跳过），被当卷尾材料
        // 剔除后整卷末件只剩 1 页，该页既不进条目也拿不到件级归并。故必须联合页型与跳过标记：
        // 判跳过（空白页走短文本短路）或页型为表格/短文本页，才认作卷尾材料。
        // 仍保留"连续不超过 MAX_TRAILING_BLANK_PAGES 页"的上限：长文书（判决书、笔录）的正文
        // 续页同样无题名，但它们必然是连续多页，页数超过这个上限，不会被误切。
        // 卷尾结构页之间会夹着同样不计页的无题名页：实测 HB07-2024-M1-1638 卷尾依次是
        // 「结案登记表(0038) → 备考表(0039) → 证物袋(0040) → 卷底(0041)」，备考表按题名已剔除，
        // 但证物袋/卷底无题名却各自抽到了责任者（"河北省康保县人民法院"），过不了
        // isTailMaterialPage 的"无内容"判据，于是并入末件，使末件区间从 0038 跨到 0041。
        // 结构页（备考表等）之后不可能再出现正式条目页，故"位于最后一个结构页之后"本身就足以
        // 认定该无题名页是卷尾材料，不再要求它没有正文内容。
        int lastStructural = -1;
        for (int i = 0; i < unit.pages.size() && i < titles.size(); i++) {
            if (isNonItemPiece(titles.get(i))) {
                lastStructural = i;
            }
        }
        int trailing = 0;
        while (trailing < indexes.size() - 1) {
            int idx = indexes.get(indexes.size() - 1 - trailing);
            if (isTitled(titles, idx)) break;
            if (!isTailMaterialPage(pageSkipped, pageTypes, pageValues, idx)
                    && !(lastStructural >= 0 && idx > lastStructural)) {
                break;
            }
            trailing++;
        }
        if (trailing == 0 || trailing > MAX_TRAILING_BLANK_PAGES) return indexes;
        return new ArrayList<>(indexes.subList(0, indexes.size() - trailing));
    }

    /**
     * 无题名页是否具备「卷尾不计页材料」的特征（空白页、纯表格页），而非某份文书的续页。
     *
     * <p>三类证据按优先级取：①判页层判定可跳过 LLM（空白页/极短文本页走短文本短路）；
     * ②页型明确为表格页/短文本页；③无页型信息时（分类器未启用）回退到「本页没抽到任何要素值」。
     * 有页型且为正文类（content_page/signature_page/tail_page/attachment_page）时一律返回 false——
     * 这类页是文书的一部分，即便无题名也不能从条目页里剔除。</p>
     */
    private static boolean isTailMaterialPage(List<Boolean> pageSkipped, List<String> pageTypes,
                                              List<Map<String, String>> pageValues, int index) {
        if (index >= 0 && index < pageSkipped.size() && Boolean.TRUE.equals(pageSkipped.get(index))) {
            return true;
        }
        String type = index >= 0 && index < pageTypes.size() ? pageTypes.get(index) : null;
        if (type != null && !type.trim().isEmpty()) {
            String t = type.trim();
            return "short_text".equals(t) || "table_content_page".equals(t) || "blank_page".equals(t);
        }
        Map<String, String> values = index >= 0 && index < pageValues.size() ? pageValues.get(index) : null;
        if (values == null) return true;
        for (String value : values.values()) {
            if (value != null && !value.trim().isEmpty()) return false;
        }
        return true;
    }

    private static boolean isTitled(List<String> titles, int index) {
        String title = index >= 0 && index < titles.size() ? titles.get(index) : null;
        return title != null && !title.trim().isEmpty();
    }

    /**
     * 件首页的页级当事人：笔录页取首部「被询问人」名单，其他页取责任者。
     *
     * 同卷两份询问笔录（如 0158 上诉人、被上诉人各一份）按被询问人分别制作，责任者都是
     * 法院，卷级分件无法据此区分方别；笔录首部的「被询问人：上诉人×××」才是区分两份
     * 同名笔录的信号（AIMP 页级解析后写入 party_roles）。
     */
    private static String partyForPiece(Map<String, String> values) {
        String party = values.getOrDefault("responsible_party", "");
        String title = values.getOrDefault("title", "");
        if (title == null || !title.contains("笔录")) return party;
        String roles = values.get("party_roles");
        if (roles == null || roles.trim().isEmpty()) return party;
        try {
            JsonNode asked = mapper.readTree(roles).get("被询问人");
            if (asked == null || !asked.isArray() || asked.size() == 0) return party;
            List<String> names = new ArrayList<>();
            for (JsonNode node : asked) {
                String name = node.asText("").trim();
                if (!name.isEmpty()) names.add(name);
            }
            return names.isEmpty() ? party : String.join("、", names);
        } catch (Exception e) {
            return party;
        }
    }

    /**
     * 证件类页面的责任者兜底（仅件内四级细分开启时启用）。
     *
     * <p>身份证／户口簿／营业执照这类证件的「责任者」在提示词里要求取证件本人姓名，
     * 但模型常回空——件内细分就拿不到「责任者变」这一信号，两份不同人的身份证会被并成
     * 一件。此时改用页级「当事人」（{@code dangshiren}）：证面上的姓名栏就是它。
     * 关闭四级细分时不启用，保证改造前后逐字节一致。</p>
     */
    private static String partyForPiece(Map<String, String> values, boolean certificateFallback) {
        String resolved = partyForPiece(values);
        if (!certificateFallback || (resolved != null && !resolved.trim().isEmpty())) {
            return resolved;
        }
        if (!isCertificateTitle(values.getOrDefault("title", ""))) {
            return resolved;
        }
        String holder = values.getOrDefault("dangshiren", "");
        return holder == null ? "" : holder.trim();
    }

    /** 证照类文种：页面上的「责任者」应取证件本人/本单位，而不是签发机关。 */
    private static boolean isCertificateTitle(String title) {
        String t = title == null ? "" : title;
        for (String word : new String[]{"身份证", "户口簿", "户口本", "常住人口", "营业执照",
                "法定代表人身份证明", "执业证", "组织机构代码证"}) {
            if (t.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 卷宗封面页抽到的原/被告名单（JSON 字符串）：整卷只有封面页带该字段，取第一个非空值。 */
    /**
     * 卷级「原告」列的角色归并顺序：取**第一个非空角色**的名单，不跨角色并集。
     * 二审卷的「上诉人」可能原本是被告，与原审原告并到一列会把双方混起来；
     * 故优先原审角色，取不到才退回上诉人称谓。口径见
     * docs/design/party-role-extraction-design.md 3.4；调整口径只改这两张表。
     */
    private static final List<String> PLAINTIFF_ROLE_ORDER = Arrays.asList(
            "公诉机关", "自诉人", "原告", "原审原告", "上诉人", "申请执行人", "申请人");
    /** 卷级「被告」列的角色归并顺序，规则同 {@link #PLAINTIFF_ROLE_ORDER} */
    private static final List<String> DEFENDANT_ROLE_ORDER = Arrays.asList(
            "被告人", "被告", "原审被告", "被上诉人", "被申请执行人", "被执行人");
    /** 卷级「第三人」列：直接取角色栏的「第三人」名单（第三人通常单列，无需多角色归并） */
    private static final List<String> THIRD_ROLE_ORDER = Collections.singletonList("第三人");

    /**
     * 卷级当事人名单按「原告 / 被告 / 第三人」归一后下传 AIMP。
     *
     * <p>AIMP 归桶用的客户词表里方别只有原告、被告、第三人三种；二审卷封面上的原始角色名
     * 却是「上诉人 / 被上诉人」。不归一时，按方别分叉的词条（律师执业证、营业执照这类身份证
     * 明）会因 {@code '被上诉人' != '被告'} 选不中三级类别而留空，而唯一类别的文种不受影响
     * ——表现为"只有证照件的材料类别空着"。</p>
     *
     * <p>归并顺序复用件级「原告 / 被告」列的同一组常量，不另立一套口径。</p>
     */
    private static String normalizedPartyRoles(List<Map<String, String>> pageValues) {
        String raw = firstPartyRoles(pageValues);
        if (raw == null) return null;
        try {
            // 先建卷级实体注册表：观察值 = 各页角色栏姓名 + 各页责任者。
            // 证照（营业执照等）责任者只在页级出现，与封面名单的一字之差靠这里归并，
            // AIMP 判方别时就能认得出来（FJ01「闽建／间建」实测）。
            Map<String, Integer> counts = new LinkedHashMap<>();
            Map<String, Set<Integer>> occurrences = new LinkedHashMap<>();
            Set<String> authoritative = new LinkedHashSet<>();
            if (pageValues != null) {
                for (int idx = 0; idx < pageValues.size(); idx++) {
                    Map<String, String> values = pageValues.get(idx);
                    if (values == null) continue;
                    String roles = values.get("party_roles");
                    if (roles != null && !roles.trim().isEmpty()) {
                        for (List<String> names : VolumeSummary.parsePartyRoles(roles).values()) {
                            for (String name : names) {
                                collectObservation(counts, occurrences, name, idx, 1);
                            }
                        }
                    }
                    // 证照/文书印面责任者比封面名单可信，权重 2（平票时由它定规范名）
                    String responsible = values.get("responsible_party");
                    collectObservation(counts, occurrences, responsible, idx, 2);
                    if (responsible != null && !responsible.trim().isEmpty()) {
                        authoritative.add(responsible.trim());
                    }
                }
            }
            VolumeEntityRegistry registry = VolumeEntityRegistry.build(counts, occurrences, authoritative);

            JsonNode root = mapper.readTree(raw);
            if (root == null || !root.isObject()) return raw;
            ObjectNode out = mapper.createObjectNode();
            mergeRoleNames(root, out, "原告", PLAINTIFF_ROLE_ORDER, registry);
            mergeRoleNames(root, out, "被告", DEFENDANT_ROLE_ORDER, registry);
            mergeRoleNames(root, out, "第三人", THIRD_ROLE_ORDER, registry);
            // 三方之外的角色原样保留：AIMP 只按名单成员名认方别，多余键不参与归桶，
            // 但保留可避免影响其它按角色名做的判定。
            java.util.Iterator<Map.Entry<String, JsonNode>> it = root.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String role = e.getKey();
                if (out.has(role) || PLAINTIFF_ROLE_ORDER.contains(role)
                        || DEFENDANT_ROLE_ORDER.contains(role) || THIRD_ROLE_ORDER.contains(role)) {
                    continue;
                }
                out.set(role, e.getValue());
            }
            // 别名表下传：AIMP 先按 aliases 把页级责任者映射到规范名，再与方别名单比较，
            // 不在 AIMP 里再写一套编辑距离规则。
            if (registry.hasAliases()) {
                ArrayNode entities = out.putArray("entities");
                for (VolumeEntityRegistry.Entity entity : registry.entities()) {
                    ObjectNode item = entities.addObject();
                    item.put("name", entity.canonical);
                    ArrayNode aliases = item.putArray("aliases");
                    for (String alias : entity.aliases) aliases.add(alias);
                }
            }
            return mapper.writeValueAsString(out);
        } catch (Exception e) {
            logger.debug("卷级当事人名单归一失败，沿用原值：{}", e.toString());
            return raw;
        }
    }

    private static void collectObservation(Map<String, Integer> counts,
                                           Map<String, Set<Integer>> occurrences,
                                           String name, int page, int weight) {
        if (name == null || name.trim().isEmpty()) return;
        String key = name.trim();
        counts.merge(key, Math.max(1, weight), Integer::sum);
        occurrences.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(page);
    }

    /** 把 order 里各角色名下的姓名合并去重后写入 target 键（保持出现顺序，按注册表取规范名）。 */
    private static void mergeRoleNames(JsonNode root, ObjectNode out, String target,
                                       List<String> order, VolumeEntityRegistry registry) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        JsonNode existing = out.get(target);
        if (existing != null && existing.isArray()) {
            for (JsonNode n : existing) names.add(n.asText(""));
        }
        for (String role : order) {
            JsonNode arr = root.get(role);
            if (arr == null || !arr.isArray()) continue;
            for (JsonNode n : arr) {
                String name = n.asText("").trim();
                if (name.isEmpty()) continue;
                String canonical = registry == null ? name : registry.canonicalOf(name);
                if (canonical != null && !canonical.isEmpty()) names.add(canonical);
            }
        }
        if (!names.isEmpty()) {
            ArrayNode a = out.putArray(target);
            for (String n : names) a.add(n);
        }
    }

    private static String firstPartyRoles(List<Map<String, String>> pageValues) {
        if (pageValues == null) return null;
        for (Map<String, String> values : pageValues) {
            if (values == null) continue;
            String roles = values.get("party_roles");
            if (roles != null && !roles.trim().isEmpty()) return roles;
        }
        return null;
    }

    /**
     * 把「条目页序号」空间的页级责任者铺回卷内列表序号空间，再交给 {@link PartyTitleComposer}。
     * 件区间此时已是列表序号（{@code mapToVolumeIndexes} 之后），按 startPage/endPage 直接取页。
     */
    private static void composePartyTitles(List<TitleSplitter.Piece> pieces, UnitScanner.Volume unit,
                                           List<Integer> itemIndexes, List<String> itemParties,
                                           String partyRolesJson) {
        List<String> partiesByPage = new ArrayList<>(unit.pages.size());
        for (int i = 0; i < unit.pages.size(); i++) {
            partiesByPage.add("");
        }
        for (int k = 0; k < itemIndexes.size() && k < itemParties.size(); k++) {
            int idx = itemIndexes.get(k);
            if (idx >= 0 && idx < partiesByPage.size()) {
                partiesByPage.set(idx, itemParties.get(k) == null ? "" : itemParties.get(k));
            }
        }
        PartyTitleComposer.compose(pieces, partiesByPage, partyRolesJson);
    }

    /**
     * 编目规范名映射（纸面标题简写/别写 → 立卷归档条项名）。
     *
     * <p>与 AIMP {@code extraction_processor._COURT_TITLE_CANON} 同口径，只取其中
     * 「与卷级审级/件位置无关」的精确映射；审级相关项（非税收入一般缴款书 → 一审/上诉
     * 案件受理费缴费凭证）在 {@link #canonicalizePieceTitles} 里按审级单独处理。</p>
     *
     * <p>只在 grounding 降级分件路径执行：生成式引擎的件题名已由模型规范，不再改写，
     * 既有评测基线保持逐字节一致。</p>
     */
    private static final Map<String, String> COURT_TITLE_CANON = new LinkedHashMap<>();

    static {
        // 真值来源（唯一依据）：客户 Word《案件编目规则》与
        // docs/biz/法院民事一审案件编目规则-导入模板-修订.csv 的「原题名」列。
        // 目标值必须是两份真值里确实存在的名字，查不到的名字不得作为目标值。
        // 客户 Word 第 565 行条项名为「法庭笔录」（样例「法庭笔录 20260427」）；
        // 纸面标题各地另有「法庭审理笔录／开庭审判笔录」写法，统一归一到该条项名。
        COURT_TITLE_CANON.put("法庭审理笔录", "法庭笔录");
        COURT_TITLE_CANON.put("开庭审判笔录", "法庭笔录");
        // 模型/旧词表可能直接吐「庭审笔录」（非客户真值名），一并归一到条项名
        COURT_TITLE_CANON.put("庭审笔录", "法庭笔录");
        // 模型偶有漏字（实测「庭审判笔录」）
        COURT_TITLE_CANON.put("庭审判笔录", "法庭笔录");
        // 物证处理材料（CSV 排序号 29 / Word 第 749 行）；纸面常写作「证物处理单」
        COURT_TITLE_CANON.put("证物处理单", "物证处理材料");
        // 传票（Word 第 508 行 / l1-catalog level4_title=「传票」，level3=「开庭传票」）：
        // 纸面标题「传票」本身就是客户四级文种，**不得**改写成三级名「开庭传票」。
        // 执行手续材料（CSV 排序号 26）
        COURT_TITLE_CANON.put("申请执行书", "执行手续材料");
        COURT_TITLE_CANON.put("执行申请书", "执行手续材料");
        // 公告费收据（l1-catalog level4_title=公告费缴费凭证）
        COURT_TITLE_CANON.put("公告费收据", "公告费缴费凭证");
        // 报纸刊登的法院公告（level4_title=公告，level3=开庭公告）
        COURT_TITLE_CANON.put("人民法院报", "公告");
        COURT_TITLE_CANON.put("法院公告", "公告");
        // 律师事务所公函（level4_title=法律服务所函）
        COURT_TITLE_CANON.put("律师事务所公函", "法律服务所函");
        // 上诉案件移送函（Word 第 713 行）；真值无「存根」变体，去掉括号注记即可
        COURT_TITLE_CANON.put("上诉案件移送函（存根）", "上诉案件移送函");
        // 起诉状（Word 第 62 行「原告张三起诉状」/ CSV 有「起诉状」）；
        // 「民事起诉状」不是客户真值名，同类归一
        COURT_TITLE_CANON.put("民事诉状", "起诉状");
        COURT_TITLE_CANON.put("民事起诉状", "起诉状");
        // 送达地址确认书（CSV 排序号 27 / Word 第 695 行）
        COURT_TITLE_CANON.put("地址确认书", "送达地址确认书");
        // 注：调解笔录、协助调查函、调查笔录在客户 CSV 里各是独立条目，保留原名不改写；
        // 仲裁裁决书／仲裁申请书、认定结论书两份真值均无条目，按各自上级大类的
        // 独立附件单列，保留纸面原名（详见 docs/biz/编目规则-甲方待确认清单.md）。
    }

    /** 非税收入一般缴款书按审级改写为一审/上诉案件受理费缴费凭证。 */
    private static final String NON_TAX_RECEIPT = "非税收入一般缴款书";

    /**
     * 页级题名的「残片」口径：表格列名、页脚角标、纯金额/日期等，本身不是文书文种。
     *
     * <p>只有这类件名才允许用页级 {@code doc_type} 覆盖——否则会把卷级分件已经规范化好的
     * 件名（AIMP 的「诉讼费凭证／上级法院退卷函／法庭笔录」，或方别渲染名「被告举证材料」）
     * 改回纸面原文（「非税收入一般缴款书／开庭审判笔录」）。grounding 链路实测：件名被
     * doc_type 无差别覆盖是 title exact 从 0.37 掉到 0.20 的主因。
     */
    private static final Set<String> DOC_TYPE_FRAGMENT_TITLES = new HashSet<>(Arrays.asList(
            "序号", "编号", "名称", "户名", "账号", "存款", "金额", "日期", "备注", "摘要",
            "合计", "小计", "项目", "页码", "签字", "签名", "盖章",
            "卷内目录", "备考表", "卷底", "证物袋"));

    /**
     * 证照卡面的栏位名：页面上确实是这些字，但不是文书标题。
     *
     * <p>结婚证内页首行是「持证人」+姓名（第 2 行才是「登记日期」、第 3 行「结婚证字号」），
     * 页级 doc_type 已由规则判为「结婚证」。这类件名只做**题名替换**，不参与件边界判定——
     * 若并入 {@link #DOC_TYPE_FRAGMENT_TITLES}，无独立标题的页会被并进前一件身份证
     * （BJ01-2026-M1-0387 实测 0016 结婚证被并入 0015 居民身份证）。</p>
     */
    private static final Set<String> FORM_FIELD_PIECE_TITLES = new HashSet<>(Arrays.asList(
            "持证人"));

    /** 件名是否为残片（空、列名、纯数字/金额/日期角标、单字）。 */
    static boolean isFragmentTitle(String title) {
        if (title == null) return true;
        String t = title.trim();
        if (t.isEmpty()) return true;
        if (DOC_TYPE_FRAGMENT_TITLES.contains(t)) return true;
        if (t.length() <= 1) return true;
        // 纯符号标题（OCR 把整行标题读成「*×」「※※」这类）没有辨识度，按残片处理，
        // 交由页级 doc_type 补题名，避免把符号当件名落表（FJ01-2026-M1-0641 件14 实测）。
        if (!t.matches(".*[\\u4e00-\\u9fffA-Za-z0-9].*")) return true;
        if (t.matches("[0-9０-９.,，、:：\\-－/／]+")) return true;
        return t.matches("^[0-9０-９]{4}[年./／\\-][0-9０-９]{1,2}[月./／\\-][0-9０-９]{1,2}日?$");
    }

    /**
     * 机构/主体名后缀：件首页抬头被当成题名时（「安徽天禾律师事务所」，实际文种是单字「函」），
     * 这类件名不是文种，须由页级 doc_type 替换。
     */
    private static final String[] INSTITUTION_SUFFIXES = {
            "律师事务所", "法律服务所", "事务所", "有限责任公司", "股份有限公司", "有限公司",
            "公司", "集团", "银行", "信用社", "医院", "卫生院", "学校", "大学", "学院",
            "中学", "小学", "幼儿园", "研究院", "研究所", "法院", "人民检察院", "检察院",
            "公安局", "派出所", "司法局", "管理局", "委员会", "协会", "学会", "基金会",
            "合作社", "服务中心", "中心"};

    /** 文种/材料名后缀：以这些结尾的件名是材料名（「…影像检查报告单」），不得当机构名替换。 */
    private static final String[] DOC_TYPE_SUFFIXES = {
            "书", "状", "证", "函", "表", "单", "录", "清单", "目录", "报告", "意见", "证明",
            "合同", "协议", "通知", "公告", "回证", "确认书", "决定", "裁定", "判决", "调解",
            "笔录", "材料", "凭证", "发票", "收据", "明细", "记录", "照片", "说明"};

    /**
     * 件名是否为「纯机构名」：整串以机构后缀结尾，且不以任何文种后缀结尾。
     *
     * <p>先判文种后缀，避免误伤「合肥市第一人民医院影像检查报告单」这类含机构名的真实材料名；
     * 只有整串就是一个机构名（抬头被当标题）时才返回 true。
     */
    /** 件名是否为证照卡面的栏位名（「持证人」）：只用于题名替换，不影响件边界。 */
    static boolean isFormFieldPieceTitle(String title) {
        if (title == null) return false;
        String t = title.trim();
        // OCR 常把栏位与填写内容连写（「持证人 周雅琴」），按前缀判，不能只判全等
        for (String mark : FORM_FIELD_PIECE_TITLES) {
            if (t.equals(mark) || t.startsWith(mark)) return true;
        }
        return false;
    }

    static boolean isInstitutionName(String title) {
        if (title == null) return false;
        String t = title.replaceAll("[\\s\\u3000]", "");
        if (t.length() < 4) return false;
        for (String suffix : DOC_TYPE_SUFFIXES) {
            if (t.endsWith(suffix)) return false;
        }
        for (String suffix : INSTITUTION_SUFFIXES) {
            if (t.endsWith(suffix)) return true;
        }
        return false;
    }

    /** 页级文种按编目规范名归一（与件名规范化同一张表）；未命中时只做尾部清洗。 */
    static String canonicalDocType(String docType) {
        if (docType == null) return "";
        String t = TitleSplitter.cleanTitle(docType.trim());
        String mapped = COURT_TITLE_CANON.get(t);
        return mapped != null ? mapped : t;
    }

    /**
     * 件题名规范化（只改四级题名，不动件边界与纸面题名），用于 grounding 降级分件后的落表。
     *
     * <p>2026-11-28 口径：题名列只放纸面标题，别名归一结果写入 {@code level4Title}
     * （客户词表 {@code level4_title}），供「四级题名」列消费；{@code title} 保持纸面。</p>
     *
     * @param trialLevel 卷级审级（一审判 / 二审…），决定非税收入缴款书的条项名
     */
    static void canonicalizePieceTitles(List<TitleSplitter.Piece> pieces, String trialLevel) {
        if (pieces == null || pieces.isEmpty()) {
            return;
        }
        boolean second = trialLevel != null && trialLevel.contains("二审");
        // 注意：「起诉书」是甲方四级编目模板（起诉状及相关材料 排序号 6）里的合法原题名，
        // 模板会渲染为「原告{原告}起诉书」，不得改写为「民事起诉状」（该名不在模板词表内）。
        for (TitleSplitter.Piece piece : pieces) {
            String title = piece.title == null ? "" : piece.title.trim();
            if (title.isEmpty()) {
                continue;
            }
            String mapped = NON_TAX_RECEIPT.equals(title)
                    ? (second ? "上诉案件受理费缴费凭证" : "一审案件受理费缴费凭证")
                    : COURT_TITLE_CANON.get(title);
            // 纸面题名原样保留；映射结果只写四级题名，未命中时四级题名回退纸面名。
            piece.level4Title = (mapped != null && !mapped.equals(title)) ? mapped : title;
        }
    }

    private static List<Integer> allPageIndexes(int pageCount) {
        List<Integer> indexes = new ArrayList<>(pageCount);
        for (int i = 0; i < pageCount; i++) indexes.add(i);
        return indexes;
    }

    /** 卷级分件模式：rule / hybrid / llm（缺省 llm，保持既有行为）。 */
    static String resolveSplitMode() {
        String mode = ExtractionConfigStore.getString("extraction.splitMode");
        if (mode == null) return "llm";
        String m = mode.trim().toLowerCase();
        return ("rule".equals(m) || "hybrid".equals(m)) ? m : "llm";
    }

    /**
     * hybrid 模式下判断「规则不可靠、需要交给卷级 LLM 复核」，返回 null 表示规则可用。
     *
     * <p>2026-11-18 留出集复盘后收紧：对象抽不到不再触发回落——对象缺失只意味着少了一个
     * 区分维度，规则会倾向合并；而整卷交给模型反而会因模型逐页切分，把多页笔录/裁判文书
     * 拆成多件（留出集 AH01/SH02 各因此多出 9 件）。现在只在「页级题名本身不可信」时回落：
     * 低置信度占比过高，或低置信度 + 规则平均件页数异常大（疑似把多份材料并成一件）。
     */
    static String hybridFallbackReason(List<Integer> itemIndexes,
                                       List<String> pageTitles,
                                       List<Map<String, Double>> pageConfidences,
                                       int rulePieceCount, int itemPageCount) {
        if (pageConfidences == null || itemIndexes == null || itemIndexes.isEmpty()) return null;
        int scored = 0;
        int low = 0;
        for (int k = 0; k < itemIndexes.size(); k++) {
            int idx = itemIndexes.get(k);
            Map<String, Double> conf = idx >= 0 && idx < pageConfidences.size()
                    ? pageConfidences.get(idx) : null;
            if (conf == null || conf.get(TitleSplitter.TITLE_KEY) == null) continue;
            // 题名为空的续页不计入低置信：诉讼档案续页天然没有题名（一页只属于一件，
            // 续页/落款页本应无题名），把它算成「题名不可信」会虚增低置信率、误判回落。
            // 判定只针对「抽到了题名、但置信度低」的页，与 r9 的初衷一致。
            String title = pageTitles != null && k < pageTitles.size() ? pageTitles.get(k) : null;
            if (title == null || title.trim().isEmpty()) continue;
            scored++;
            if (conf.get(TitleSplitter.TITLE_KEY)
                    < TitleSplitter.MATERIAL_TITLE_CONFIDENCE_THRESHOLD) {
                low++;
            }
        }
        if (scored == 0) return null;
        double lowRatio = low / (double) scored;
        double avgPages = rulePieceCount > 0 ? itemPageCount / (double) rulePieceCount : 0;
        if (lowRatio > 0.6) {
            return String.format("题名低置信度 %.0f%%>60%%", lowRatio * 100);
        }
        if (lowRatio > 0.3 && avgPages > 6) {
            return String.format("题名低置信度 %.0f%% 且规则平均 %.1f 页/件（疑似过度合并）",
                    lowRatio * 100, avgPages);
        }
        return null;
    }

    private static int countNonEmpty(List<String> values) {
        int n = 0;
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) n++;
        }
        return n;
    }

    /**
     * 件名按页级文种补强：只在件首页 ``doc_type`` 有具体值时替换纸面题名。
     *
     * <p>背景：页级题名抽到的常是纸面残片（0394 实测「陆拾」「存款」「账号」「卷内目录」），
     * 而 ``doc_type`` 是规则派生的完整文种类别（起诉状/送达回证/询问笔录…），作件名更稳。
     *
     * <p>隔离：``doc_type`` 只在 grounding 引擎的页级结果里出现，ollama 不返回该键——
     * 因此本方法在 ollama 链路下是空操作，既有件名逐字节不变。领域包兜底类
     * 「其他材料/其他」无区分度，不参与替换。
     */
    /** 取某页的页级文种；空、「其他材料」「其他」视为无文种。 */
    private static String docTypeAt(List<Map<String, String>> pageValues, int index) {
        if (pageValues == null || index < 0 || index >= pageValues.size()) return "";
        Map<String, String> vals = pageValues.get(index);
        if (vals == null) return "";
        String dt = trimToNull(vals.get("doc_type"));
        if (dt == null || "其他材料".equals(dt) || "其他".equals(dt)) return "";
        return dt;
    }

    /**
     * 按页级文种变化在件内切分。
     *
     * <p>grounding 链路降级为规则分件（{@link TitleSplitter#split}）时只看题名相似度：
     * 无抬头证照页（结婚证、身份证、营业执照…）题名为空或只是机构抬头，会与前后同类页
     * 并成一件。这里在「具体文种发生变化」的页插入边界，切出的后段题名留空，
     * 由 {@link #applyDocTypeTitles} 用页级文种补齐；不影响已有件的首尾与顺序。
     */
    static void splitPiecesAtDocTypeChanges(List<TitleSplitter.Piece> pieces,
                                            List<Integer> itemIndexes,
                                            List<Map<String, String>> pageValues,
                                            List<String> pageTypes,
                                            List<String> titles,
                                            UnitScanner.Volume unit) {
        if (pieces == null || pieces.isEmpty() || pageValues == null || itemIndexes == null) return;
        TreeSet<Integer> boundaries = new TreeSet<>();
        String prev = "";
        for (int idx : itemIndexes) {
            // 只有「可能是新件首页」的页才能作为文种变化边界。落款/续页/附件页即使被派生
            // 出别的 doc_type（起诉状末页正文提到「出生医学证明」→ doc_type=出生医学证明），
            // 也不能切件，否则起诉状的第 4 页会被切成独立件（AH01-2026-M1-0298 实测）。
            if (!isBoundaryEligiblePage(pageTypes, titles, idx)) continue;
            String dt = docTypeAt(pageValues, idx);
            if (dt.isEmpty()) continue;
            if (!prev.isEmpty() && !dt.equals(prev)) boundaries.add(idx + 1);
            prev = dt;
        }
        if (boundaries.isEmpty()) return;
        List<TitleSplitter.Piece> out = new ArrayList<>();
        for (TitleSplitter.Piece p : pieces) {
            List<Integer> cuts = new ArrayList<>();
            for (int b : boundaries) {
                if (b > p.startPage && b <= p.endPage) cuts.add(b);
            }
            if (cuts.isEmpty()) {
                out.add(p);
                continue;
            }
            int cursor = p.startPage;
            boolean first = true;
            for (int cut : cuts) {
                out.add(copyPieceRange(p, cursor, cut - 1, unit, first));
                cursor = cut;
                first = false;
            }
            out.add(copyPieceRange(p, cursor, p.endPage, unit, false));
        }
        if (out.size() != pieces.size()) {
            pieces.clear();
            pieces.addAll(out);
        }
    }

    /** 该页能否作为「新件」的起点（文种变化切件的边界候选）。 */
    private static boolean isBoundaryEligiblePage(List<String> pageTypes, List<String> titles, int idx) {
        String type = idx < pageTypes.size() && pageTypes.get(idx) != null
                ? pageTypes.get(idx).trim() : "";
        if (type.contains("signature") || type.contains("continuation") || type.contains("tail")
                || type.contains("attachment") || type.contains("short_text")
                || type.contains("blank")) {
            return false;
        }
        String title = idx < titles.size() ? titles.get(idx) : null;
        return !TitleSplitter.isAttachmentHeading(title);
    }

    /** 复制件区间；keepTitle=false 的新段题名留空，交给页级文种补齐。 */
    private static TitleSplitter.Piece copyPieceRange(TitleSplitter.Piece src, int start, int end,
                                                      UnitScanner.Volume unit, boolean keepTitle) {
        TitleSplitter.Piece p = new TitleSplitter.Piece();
        p.startPage = start;
        p.endPage = end;
        p.title = keepTitle ? src.title : "";
        p.level4Title = keepTitle ? src.level4Title : "";
        // 材料类别随件继承：切件只发生在文种变化点，新段与源件同属一个材料类别
        // （送达回证+EMS 详情单、身份证明材料里的营业执照、鉴定意见书续页）。
        // 不继承会让切出的新件 level3Title 为空（FJ01 营业执照/鉴定意见书/0088
        // 送达回证实测）；题名仍是空的，四级题名由页级文种补齐。
        p.level3Title = src.level3Title;
        p.level3Source = src.level3Source;
        p.partySide = src.partySide;
        p.partyName = src.partyName;
        p.startPageNo = pageNoAt(unit, start - 1);
        p.endPageNo = pageNoAt(unit, end - 1);
        return p;
    }

    /**
     * 证照卡面栏位题名的兜底：页级 doc_type 没抽到、但 AIMP 已按别名给出规范四级题名时，
     * 题名改用四级题名（结婚证内页首行是「持证人」+姓名，不是文书标题）。
     * 只在题名本身是栏位名时生效，不影响正常纸面标题。
     */
    private static void applyFormFieldTitles(List<TitleSplitter.Piece> pieces) {
        if (pieces == null) return;
        for (TitleSplitter.Piece p : pieces) {
            if (!isFormFieldPieceTitle(p.title)) continue;
            String level4 = trimToNull(p.level4Title);
            if (level4 != null && !isFormFieldPieceTitle(level4)) {
                p.title = level4;
            }
        }
    }

    private static void applyDocTypeTitles(List<TitleSplitter.Piece> pieces,
                                           UnitScanner.Volume unit,
                                           List<Integer> itemIndexes,
                                           List<Map<String, String>> pageValues) {
        if (pieces == null || pieces.isEmpty() || pageValues == null) return;
        List<String> docTypeByPage = new ArrayList<>(Collections.nCopies(unit.pages.size(), ""));
        for (int idx : itemIndexes) {
            if (idx < 0 || idx >= docTypeByPage.size() || idx >= pageValues.size()) continue;
            Map<String, String> vals = pageValues.get(idx);
            if (vals == null) continue;
            String docType = trimToNull(vals.get("doc_type"));
            if (docType != null && !"其他材料".equals(docType) && !"其他".equals(docType)) {
                docTypeByPage.set(idx, docType);
            }
        }
        for (TitleSplitter.Piece p : pieces) {
            int i = p.startPage - 1;
            if (i >= 0 && i < docTypeByPage.size()) {
                String docType = docTypeByPage.get(i);
                if (!docType.isEmpty() && (isFragmentTitle(p.title)
                        || isInstitutionName(p.title) || isFormFieldPieceTitle(p.title))) {
                    // 残片（「陆拾」「账号」）、机构抬头（「安徽天禾律师事务所」，实际文种「函」）
                    // 或证照卡面栏位（「持证人」）都不是文种，用页级 doc_type 的规范名替换
                    p.title = canonicalDocType(docType);
                }
            }
        }
    }

    /**
     * 件题名清洗：去掉纯数字角标与尾部括号补注（口径与页级一致，
     * 见 {@link TitleSplitter#cleanTitle}）。
     */
    private static void cleanPieceTitles(List<TitleSplitter.Piece> pieces) {
        if (pieces == null) return;
        for (TitleSplitter.Piece p : pieces) {
            p.title = TitleSplitter.cleanTitle(p.title);
        }
    }

    /** 按条目页下标抽取全页列表的子集（越界置 null，由下游按「证据缺失」处理）。 */
    private static <T> List<T> pickByIndex(List<T> source, List<Integer> indexes) {
        if (source == null || indexes == null) return null;
        List<T> out = new ArrayList<>(indexes.size());
        for (int idx : indexes) {
            out.add(idx >= 0 && idx < source.size() ? source.get(idx) : null);
        }
        return out;
    }

    /**
     * 把「条目页序号」空间的件区间映射回 {@code unit.pages} 的列表序号，并补上卷内页号。
     * 分件（卷级 LLM 或字符串相似度）只看到条目页，其页序与卷内页号都不是列表序号，
     * 落行、切页区间、单元格定位都以列表序号为准，故必须映射一次。
     */
    private static List<TitleSplitter.Piece> mapToVolumeIndexes(List<TitleSplitter.Piece> items,
                                                                List<Integer> itemIndexes,
                                                                UnitScanner.Volume unit) {
        List<TitleSplitter.Piece> pieces = new ArrayList<>(items.size());
        for (TitleSplitter.Piece p : items) {
            int startIdx = itemIndexes.get(clampIndex(p.startPage - 1, itemIndexes.size()));
            int endIdx = itemIndexes.get(clampIndex(p.endPage - 1, itemIndexes.size()));
            TitleSplitter.Piece mapped = new TitleSplitter.Piece();
            mapped.startPage = startIdx + 1;
            mapped.endPage = endIdx + 1;
            mapped.title = p.title;
            // 四级题名（客户词表 level4_title 映射后的成品名）必须随件一起搬运：
            // 结果表「四级题名」列取自该字段，漏拷会让整列回退成题名（0394 实测）。
            mapped.level4Title = p.level4Title;
            mapped.level3Title = p.level3Title;
            mapped.level3Source = p.level3Source;
            mapped.startPageNo = pageNoAt(unit, startIdx);
            mapped.endPageNo = pageNoAt(unit, endIdx);
            pieces.add(mapped);
        }
        return pieces;
    }

    /**
     * 把条目页集合里「未被任何件覆盖」的页并入其前一件（页序靠前的第一件之前则前移件首）。
     *
     * <p>分件结果（尤其卷级 LLM 的件区间）只回答"哪些连续页属于同一件"，不保证区间并集恰好
     * 等于全部条目页：末件的续页可能整页无人认领，件与件之间也可能留缝。这些页既不是卷前/
     * 卷尾材料（已由 {@link #itemPageIndexes} 排除），就必须落到某个件里，否则会在结果表里
     * 凭空缺失。落位口径与人工调整一致——续页归属前一文书，故并入前一件而非另起新件。</p>
     */
    static void appendUncoveredItemPages(List<TitleSplitter.Piece> pieces,
                                         List<Integer> itemIndexes,
                                         UnitScanner.Volume unit) {
        if (pieces == null || pieces.isEmpty()) return;
        boolean[] covered = new boolean[unit.pages.size()];
        for (TitleSplitter.Piece p : pieces) {
            int from = Math.max(0, p.startPage - 1);
            int to = Math.min(p.endPage - 1, covered.length - 1);
            for (int i = from; i <= to; i++) covered[i] = true;
        }
        for (int idx : itemIndexes) {
            if (idx < 0 || idx >= covered.length || covered[idx]) continue;
            TitleSplitter.Piece host = null;
            for (TitleSplitter.Piece p : pieces) {
                if (p.startPage - 1 <= idx) host = p;
                else break;
            }
            if (host == null) {
                // 落在第一件之前：把件首前移，避免该页被排除在条目外
                host = pieces.get(0);
                host.startPage = idx + 1;
                host.startPageNo = pageNoAt(unit, idx);
            } else {
                host.endPage = Math.max(host.endPage, idx + 1);
                host.endPageNo = pageNoAt(unit, host.endPage - 1);
            }
            covered[idx] = true;
        }
    }

    private static int clampIndex(int index, int size) {
        if (index < 0) return 0;
        return Math.min(index, size - 1);
    }

    private static Integer pageNoAt(UnitScanner.Volume unit, int index) {
        if (!unit.numberedPages || index < 0 || index >= unit.pageNos.size()) return null;
        return unit.pageNos.get(index);
    }

    // ─────────────────────── 证据清单引导的举证材料叠分件 ───────────────────────

    /** 证据名称尾部噪声括注：内容为份数/页数/张数等数量，或复印件/原件等载体说明时去掉。 */
    private static final Pattern EVIDENCE_NOISE_PAREN =
            Pattern.compile("[（(]\\s*([^（）()]*)\\s*[）)]\\s*$");
    private static final Pattern EVIDENCE_NOISE_TAIL =
            Pattern.compile("[（(]?\\s*(复印件|原件|复制件|打印件|扫描件|影印件|节选|摘录)\\s*[）)]?\\s*$");
    /** 证据名称尾部的日期（2024-06-28 / 2024.6.28 / 2024年6月28日 / OCR 丢分隔的「2014 03-25」） */
    private static final Pattern EVIDENCE_TRAILING_DATE = Pattern.compile(
            "\\s*[0-9]{4}\\s*[-/.年]?\\s*[0-9]{1,2}\\s*[-/.月]?\\s*[0-9]{1,2}\\s*日?\\s*$");
    private static final Pattern EVIDENCE_TRAILING_CN_DATE = Pattern.compile(
            "\\s*[〇零一二三四五六七八九]{4}\\s*年\\s*[〇零一二三四五六七八九十]{1,2}\\s*月"
                    + "\\s*[〇零一二三四五六七八九十]{1,3}\\s*日\\s*$");
    /** 「证据12」这类编号：OCR 常把它混进名称列，位置与写法都不稳定，直接全局去掉 */
    private static final Pattern EVIDENCE_NUMBER = Pattern.compile(
            "证据\\s*[0-9一二三四五六七八九十百]+");
    /** 前导编号：附件N / 材料N / 纯序号「1.」 */
    private static final Pattern EVIDENCE_LEADING_NO = Pattern.compile(
            "^\\s*(附件|材料)\\s*[0-9一二三四五六七八九十百]+\\s*[:：.、]?\\s*");
    private static final Pattern EVIDENCE_LEADING_DIGIT = Pattern.compile(
            "^\\s*[0-9]{1,3}\\s*[.、:：)）]\\s*");
    /** 残留的「号/第」与首个数字（OCR 把编号拆到名称列，如「号 证据1 借条」「1 利息结算清单」） */
    private static final Pattern EVIDENCE_LEADING_RESIDUE = Pattern.compile(
            "^\\s*[号第\\s.、:：]+");
    private static final Pattern EVIDENCE_LEADING_BARE_DIGIT = Pattern.compile(
            "^[0-9]{1,3}\\s*(?=[\\u4e00-\\u9fa5《])");
    private static final Pattern EVIDENCE_LEADING_PARTY = Pattern.compile(
            "^\\s*(被上诉人|上诉人|被申请人|申请人|原告|被告|第三人)\\s*");
    private static final Pattern EVIDENCE_QUANTITY = Pattern.compile(
            ".*[0-9一二三四五六七八九十两]+\\s*(份|笔|页|张|项|条|次|组|册|本)$");
    private static final String[] EVIDENCE_NOISE_WORDS = {
            "复印件", "原件", "复制件", "打印件", "扫描件", "影印件", "截图", "节选", "摘录",
            "正本", "副本", "电子版"
    };

    /** 描述型长名称阈值：达到该字数才做「文种主干」提取；短名称（规整清单行）一律原样。 */
    private static final int EVIDENCE_LONG_NAME = 8;
    /** 组合名连接词：两侧都是文种词时整体保留（如「转账回单和发票」），不拆不削。 */
    private static final String[] EVIDENCE_CONJUNCTIONS = {"及", "和", "与"};
    /** 文种词表：用于组合名双侧判定与长名称兜底（开放表，非封闭抽屉）。 */
    private static final String[] EVIDENCE_BREED_WORDS = {
            "非税收入一般缴款书", "民事判决书", "民事裁定书", "民事调解书", "行政判决书",
            "判决书", "裁定书", "调解书", "决定书", "缴款书", "确认书", "对账单",
            "营业执照", "居民身份证", "户口簿", "结婚证", "授权委托书", "委托书",
            "银行转账回单", "转账回单", "电子回单", "回单", "转账凭证", "支付凭证", "凭证",
            "微信聊天记录", "聊天记录", "通话记录", "会议记录", "执行记录", "查询记录",
            "股东会决议", "董事会决议", "决议", "会议通知", "通知", "告知书",
            "交易明细", "明细", "清单", "台账", "台帐", "登记信息", "查询情况", "情况说明",
            "合同", "协议", "发票", "收据", "借条", "收条", "证明", "报告", "函",
            "申请书", "笔录", "公告", "记录"
    };
    /** 只剩这些泛词时不要作为文种（回退原名，宁可长也不碎）。 */
    private static final Set<String> EVIDENCE_GENERIC_WORDS = Set.of(
            "记录", "情况", "材料", "文件", "照片", "截图", "内容", "资料", "凭证", "说明", "信息");

    /** 前导「第N笔/份/次/期/批」：如「第二笔律师代理费…」 */
    private static final Pattern EVIDENCE_LEADING_SEQ = Pattern.compile(
            "^\\s*第[0-9一二三四五六七八九十百]+\\s*(笔|份|次|期|批)\\s*");
    /** 长名称清洗用：去「关于」开头、全文日期、「于/在」开头、前导主体、前导标点、尾部载体词 */
    private static final Pattern EVIDENCE_LONG_ABOUT = Pattern.compile("^\\s*关于\\s*");
    private static final Pattern EVIDENCE_LONG_DATE = Pattern.compile(
            "\\s*[0-9]{4}\\s*[年.\\-]\\s*[0-9]{1,2}\\s*[月.\\-]\\s*[0-9]{1,2}\\s*日?\\s*");
    private static final Pattern EVIDENCE_LONG_AT = Pattern.compile("^\\s*[于在]\\s*");
    private static final Pattern EVIDENCE_LONG_SUBJECT = Pattern.compile(
            "^\\s*(?:[某本该]\\S{0,8}?(?:公司|集团|单位|银行|法院|事务所|医院|学校|委员会)"
                    + "|原告|被告|第三人|申请人|被申请人|上诉人|被上诉人)\\s*");
    private static final Pattern EVIDENCE_LONG_PUNCT = Pattern.compile("^[、，,;；:\\s]+");
    private static final Pattern EVIDENCE_LONG_CARRIER_TAIL = Pattern.compile(
            "[（(]?\\s*(邮件|文件|资料|照片|截图|打印件|复印件|扫描件|影印件|电子版)\\s*[）)]?\\s*$");
    private static final Pattern EVIDENCE_BOOK_TITLE = Pattern.compile("《([^《》]{1,40})》");

    /**
     * 证据清单引导的「举证材料叠」分件（grounding 专用，受 extraction.evidenceListSplit 门控）。
     *
     * <p>举证材料叠以一张「证据目录/证据清单」表开头，表中逐行给出证据名称与页数。
     * 把连续的清单页视为叠的起点，按各行页数累加推出整叠页区间，再用
     * 「清单页 1 件 + 每份证据 1 件」替换该区间内既有的件——清单是叠内唯一自带的
     * 页数结构，定边界比页级标题信号准。</p>
     *
     * <p><b>零劣化门控</b>：清单页数 + Σ各行页数必须恰好覆盖既有件在同一区间的并集，
     * 且没有既有件跨越该区间边界；任一条件不满足就原样返回，完全走既有页级逻辑。</p>
     *
     * @param pieces            既有分件结果（页码为卷内列表序号，1 起）
     * @param unit              卷（提供「起止页号」所需的卷内页号）
     * @param pageEvidenceLists 与 {@code unit.pages} 对齐的逐页清单解析结果，非清单页为 null
     */
    static List<TitleSplitter.Piece> applyEvidenceListSplit(List<TitleSplitter.Piece> pieces,
                                                            UnitScanner.Volume unit,
                                                            List<AimpLlmClient.EvidenceList> pageEvidenceLists,
                                                            List<String> pageTitles) {
        return applyEvidenceListSplit(pieces, unit, pageEvidenceLists, pageTitles, null);
    }

    static List<TitleSplitter.Piece> applyEvidenceListSplit(List<TitleSplitter.Piece> pieces,
                                                            UnitScanner.Volume unit,
                                                            List<AimpLlmClient.EvidenceList> pageEvidenceLists,
                                                            List<String> pageTitles,
                                                            List<Map<String, String>> pageValues) {
        if (pieces == null || pieces.isEmpty() || unit == null || pageEvidenceLists == null
                || pageEvidenceLists.isEmpty()) {
            return pieces;
        }
        int pageTotal = unit.pages.size();
        List<int[]> clusters = new ArrayList<>();                 // {startIdx, endExclusive}
        List<List<TitleSplitter.Piece>> replacements = new ArrayList<>();
        int i = 0;
        while (i < pageTotal && i < pageEvidenceLists.size()) {
            AimpLlmClient.EvidenceList list = pageEvidenceLists.get(i);
            // 只有可信清单（行数足够 + 名称/页数表头齐全）才按清单切件，否则保留页级分件
            if (!isUsableEvidenceList(list) || !list.trusted) {
                i++;
                continue;
            }
            int start = i;
            int end = i;
            List<AimpLlmClient.EvidenceRow> rows = new ArrayList<>(list.rows);
            // 清单跨多页（续页）：相邻的清单页并入同一叠（续页会重复表头，逐页都能解析）
            while (end + 1 < pageTotal && end + 1 < pageEvidenceLists.size()
                    && isUsableEvidenceList(pageEvidenceLists.get(end + 1))) {
                end++;
                rows.addAll(pageEvidenceLists.get(end).rows);
            }
            i = end + 1;
            int materialPages = 0;
            boolean pagesOk = true;
            for (AimpLlmClient.EvidenceRow row : rows) {
                if (row.pageCount == null || row.pageCount <= 0) {
                    pagesOk = false;
                    break;
                }
                materialPages += row.pageCount;
            }
            if (!pagesOk || materialPages <= 0) continue;
            int clusterEnd = end + 1 + materialPages;            // 0 起、不含
            if (clusterEnd > pageTotal) continue;
            if (!clusterAlignedWithPieces(pieces, start, clusterEnd)) continue;
            // 清单页所在的既有件：它的方别/材料类别由 AIMP 整卷阶段按
            // 「页级责任者 + 封面名单」判定过，作为清单件与证据件的兜底来源。
            TitleSplitter.Piece listOwner = null;
            for (TitleSplitter.Piece p : pieces) {
                if (p.startPage - 1 <= start && p.endPage - 1 >= start) {
                    listOwner = p;
                    break;
                }
            }
            List<TitleSplitter.Piece> newPieces = buildEvidencePieces(
                    unit, start, end, list, rows, pageTitles, pageValues, listOwner);
            if (newPieces == null || newPieces.isEmpty()) continue;   // 对齐不可信 → 保留页级分件
            clusters.add(new int[]{start, clusterEnd});
            replacements.add(newPieces);
        }
        if (clusters.isEmpty()) return pieces;

        // 门控已保证区间内既有件不跨边界，直接剔除并插入新件
        List<TitleSplitter.Piece> result = new ArrayList<>();
        for (TitleSplitter.Piece p : pieces) {
            int pStart = p.startPage - 1;
            int pEnd = p.endPage - 1;
            boolean replaced = false;
            for (int[] c : clusters) {
                if (pEnd >= c[0] && pStart < c[1]) {
                    replaced = true;
                    break;
                }
            }
            if (!replaced) result.add(p);
        }
        for (List<TitleSplitter.Piece> group : replacements) result.addAll(group);
        result.sort(Comparator.comparingInt(p -> p.startPage));
        return result;
    }

    private static boolean isUsableEvidenceList(AimpLlmClient.EvidenceList list) {
        return list != null && list.isList && list.rows != null && !list.rows.isEmpty();
    }

    /**
     * 既有件是否与该叠区间「恰好对齐」：区间内每个既有件都完整落在区间内（不跨界），
     * 且首个件起于区间首、末个件止于区间末。页数与装订不符（有缝/越界）即降级。
     */
    private static boolean clusterAlignedWithPieces(List<TitleSplitter.Piece> pieces,
                                                    int startIdx, int endExclusive) {
        int minStart = Integer.MAX_VALUE;
        int maxEnd = Integer.MIN_VALUE;
        boolean any = false;
        for (TitleSplitter.Piece p : pieces) {
            int pStart = p.startPage - 1;
            int pEnd = p.endPage - 1;
            if (pEnd < startIdx || pStart >= endExclusive) continue;   // 不重叠
            any = true;
            if (pStart < startIdx || pEnd >= endExclusive) return false;  // 跨越叠边界
            minStart = Math.min(minStart, pStart);
            maxEnd = Math.max(maxEnd, pEnd);
        }
        return any && minStart == startIdx && maxEnd == endExclusive - 1;
    }

    /**
     * 由清单生成「清单页 1 件 + 每份证据 1 件」。
     *
     * <p>合并优先：同文种（清洗后同名）合并为一件，不按页级标签拆细。</p>
     * <p>对齐：用页级标题对相邻组做局部换序，纠正「清单行序 ≠ 装订序」；
     * 页级标题覆盖不足或对齐分过低时返回 {@code null}，表示不可信、保留页级分件（零劣化）。</p>
     */
    private static List<TitleSplitter.Piece> buildEvidencePieces(UnitScanner.Volume unit,
                                                                 int listStart, int listEnd,
                                                                 AimpLlmClient.EvidenceList list,
                                                                 List<AimpLlmClient.EvidenceRow> rows,
                                                                 List<String> pageTitles,
                                                                 List<Map<String, String>> pageValues,
                                                                 TitleSplitter.Piece listOwner) {
        // 1) 按文种合并（合并优先）：同一文种多行合成一件，总页数为各行页数之和。
        //    同时保留该组首个清单行携带的四级题名/材料类别（AIMP 已按客户词表映射），
        //    新建件时原样落列——否则这两个结果列会回退成题名/空值。
        LinkedHashMap<String, Integer> groups = new LinkedHashMap<>();
        Map<String, String> groupLevel4 = new HashMap<>();
        for (AimpLlmClient.EvidenceRow row : rows) {
            int pages = row.pageCount == null ? 0 : row.pageCount;
            if (pages <= 0) continue;
            // 清洗后不是可用文种（「*×」「5」这类 OCR 残片）时用空键占位，
            // 待页区间确定后改用该位置的页级标题（见下方 emit 处）。
            String name = cleanEvidenceName(row.nameRaw);
            if (!groups.containsKey(name)) {
                // AIMP 未命中客户词表时会把 name_raw 原样回填到 level4Title，
                // 直接落列会把「证据4 收条 2014-11-12」这类带序号的清单名当四级题名。
                // 与原名相同即视为「未映射」，置空后由下面的清洗名兜底。
                String raw = row.nameRaw == null ? "" : row.nameRaw.trim();
                String l4 = row.level4Title == null ? "" : row.level4Title.trim();
                groupLevel4.put(name, l4.equals(raw) ? "" : l4);
            }
            groups.merge(name, pages, Integer::sum);
        }
        if (groups.isEmpty()) return null;

        // 2) 用页级标题对齐组序：只在有足够标题覆盖时启用，否则保持清单首现顺序
        List<Map.Entry<String, Integer>> ordered = new ArrayList<>(groups.entrySet());
        int materialStart = listEnd + 1;                            // 材料首页（0 起）
        int materialPages = 0;
        for (Integer pages : groups.values()) materialPages += pages;
        int titled = 0;
        for (int k = materialStart; k < materialStart + materialPages; k++) {
            if (pageTitles != null && k >= 0 && k < pageTitles.size()
                    && pageTitles.get(k) != null && !pageTitles.get(k).trim().isEmpty()) {
                titled++;
            }
        }
        double coverage = materialPages <= 0 ? 0.0 : titled / (double) materialPages;
        if (pageTitles != null && coverage >= 0.4) {
            alignEvidenceGroups(ordered, pageTitles, materialStart);
            if (alignmentScore(ordered, pageTitles, materialStart) < 0.30) {
                return null;                                        // 页级标签对不上 → 降级
            }
        }

        // 3) 按最终组序生成连续页区间
        //    清单内材料的材料类别统一落「X举证材料」（2026-12-02 用户裁定，覆盖早间
        //    「只搬清单行映射、未映射留空」）：清单里的材料本身就是该方的举证材料，
        //    清单行自带的具体类别（公积金缴存明细/出生医学证明等）不再用于清单内件，
        //    否则同一叠举证材料会被拆成多个类别。方别取清单标题或所属件，判不出则留空。
        String ownerSide = listOwner == null ? null : listOwner.partySide;
        if (ownerSide == null && listOwner != null) {
            // 所属件由「身份证等 + 清单页」并成一件时，AIMP 常只给出带方别前缀的
            // 材料类别（「原告身份证明、授权委托书…」）而 partySide 为空；从类别前缀
            // 取方别仍属 AIMP 的判定结果，不是凭空猜。
            ownerSide = sideFromCategory(listOwner.level3Title);
        }
        String side = evidenceSideOf(list.title);
        if (side == null) {
            // 标题只写「证据目录」时，用清单页「提交人：原告/被告」栏解析出的方别兜底
            side = evidenceSideOf(list.party);
        }
        // 卷级当事人名单：用于「责任者 → 当事人」比对。必须汇总全卷 party_roles，
        // 不能只看封面——封面常漏人（HN02 被告公司在封面缺失，只在判决书/答辩状角色栏出现）。
        Map<String, List<String>> roles = aggregatedPartyRoleMap(pageValues);
        if (side == null && !roles.isEmpty()) {
            Map<String, String> listValues = pageValues != null && listStart >= 0
                    && listStart < pageValues.size() ? pageValues.get(listStart) : null;
            side = sideOfResponsibleParty(
                    listValues == null ? null : listValues.get("responsible_party"), roles);
        }
        if (side == null && !roles.isEmpty()) {
            // 清单页责任者 OCR 出错、或同时命中多个角色时，用材料页责任者众数兜底；
            // 众数比相邻件更可靠，故排在 ownerSide 之前。平票或都未命中才留空。
            side = sideByResponsiblePartyMode(pageValues, listEnd + 1, materialPages, roles);
        }
        if (side == null) side = ownerSide;
        String sideLevel3 = evidenceMaterialCategory(side);
        List<TitleSplitter.Piece> out = new ArrayList<>();
        TitleSplitter.Piece listPiece = new TitleSplitter.Piece();
        listPiece.startPage = listStart + 1;
        listPiece.endPage = listEnd + 1;
        listPiece.title = normalizeEvidenceListTitle(list.title);
        // 清单页自身的四级题名/材料类别（AIMP 按客户词表给；缺失才回退「证据清单」/方别类别）
        listPiece.level4Title = list.level4Title == null || list.level4Title.trim().isEmpty()
                ? "证据清单" : list.level4Title.trim();
        String listLevel3 = list.level3Title == null ? "" : list.level3Title;
        listPiece.level3Title = listLevel3.trim().isEmpty() ? sideLevel3 : listLevel3;
        listPiece.startPageNo = pageNoAt(unit, listStart);
        listPiece.endPageNo = pageNoAt(unit, listEnd);
        applyEvidenceParty(listPiece, list.title);
        if (listPiece.partySide == null) listPiece.partySide = side;
        out.add(listPiece);

        int cursor = materialStart;
        for (Map.Entry<String, Integer> e : ordered) {
            int pages = e.getValue();
            TitleSplitter.Piece p = new TitleSplitter.Piece();
            p.startPage = cursor + 1;
            p.endPage = cursor + pages;
            // 题名：可信纸面标题 > 清单行名 > 该页页级文种。清单行名也不可用时留空，
            // 绝不写「材料」这类臆造名（HN02-2026-M1-0175 页 55「材料」实测）。
            String paperTitle = firstUsablePageTitle(pageTitles, cursor, pages);
            String groupKey = e.getKey() == null ? "" : e.getKey().trim();
            p.title = !paperTitle.isEmpty() ? paperTitle
                    : (!groupKey.isEmpty() ? groupKey : docTypeAt(pageValues, cursor));
            p.title = TitleSplitter.normalizeTraditional(p.title);
            // 四级题名/材料类别只搬清单行映射；清单未列出的一律留空，不做二次归类
            // （2026-12-02 用户口径：清单内的文种不再重新匹配材料类别）。
            String l4 = groupLevel4.get(e.getKey());
            p.level4Title = l4 == null ? "" : l4.trim();
            if (p.level4Title.isEmpty() && !groupKey.isEmpty()) p.level4Title = groupKey;
            p.level3Title = sideLevel3;
            p.startPageNo = pageNoAt(unit, cursor);
            p.endPageNo = pageNoAt(unit, cursor + pages - 1);
            applyEvidenceParty(p, list.title);
            if (p.partySide == null) p.partySide = side;
            out.add(p);
            cursor += pages;
        }
        return out;
    }

    /** 对相邻证据组做局部换序，使「组名」更贴合其页区间的页级标题（冒泡至稳定）。 */
    private static void alignEvidenceGroups(List<Map.Entry<String, Integer>> groups,
                                            List<String> titles, int start) {
        int n = groups.size();
        for (int pass = 0; pass < n; pass++) {
            boolean changed = false;
            int prefix = start;
            for (int i = 0; i + 1 < n; i++) {
                int li = groups.get(i).getValue();
                int lj = groups.get(i + 1).getValue();
                double orig = segmentScore(groups.get(i).getKey(), titles, prefix, li)
                        + segmentScore(groups.get(i + 1).getKey(), titles, prefix + li, lj);
                double swapped = segmentScore(groups.get(i + 1).getKey(), titles, prefix, lj)
                        + segmentScore(groups.get(i).getKey(), titles, prefix + lj, li);
                if (swapped > orig + 0.25) {                          // 仅明显更优才换序
                    Collections.swap(groups, i, i + 1);
                    changed = true;
                }
                prefix += groups.get(i).getValue();
            }
            if (!changed) break;
        }
    }

    private static double alignmentScore(List<Map.Entry<String, Integer>> groups,
                                         List<String> titles, int start) {
        if (groups.isEmpty()) return 0.0;
        double sum = 0.0;
        int cursor = start;
        for (Map.Entry<String, Integer> e : groups) {
            sum += segmentScore(e.getKey(), titles, cursor, e.getValue());
            cursor += e.getValue();
        }
        return sum / groups.size();
    }

    /** 一个组名与其页区间内页级标题的平均相似度；无标题页不计入。 */
    private static double segmentScore(String group, List<String> titles, int start, int len) {
        if (len <= 0 || titles == null) return 0.0;
        double sum = 0.0;
        int n = 0;
        for (int k = start; k < start + len; k++) {
            String title = k >= 0 && k < titles.size() ? titles.get(k) : "";
            if (title == null || title.trim().isEmpty()) continue;
            sum += evidenceLabelScore(group, title);
            n++;
        }
        return n == 0 ? 0.0 : sum / n;
    }

    private static final Pattern EVIDENCE_LABEL_NOISE =
            Pattern.compile("[\\s\\u3000（）()【】\\[\\]、，,。.;；:：]");

    /** 组名与页级标题的相似度：含则高，否则按去重字符 Dice 系数（上限 0.8）。 */
    private static double evidenceLabelScore(String group, String pageTitle) {
        String a = EVIDENCE_LABEL_NOISE.matcher(group == null ? "" : group).replaceAll("");
        String b = EVIDENCE_LABEL_NOISE.matcher(pageTitle == null ? "" : pageTitle).replaceAll("");
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        if (a.equals(b)) return 1.0;
        if (a.contains(b) || b.contains(a)) return 0.9;
        Set<Character> sa = new HashSet<>();
        Set<Character> sb = new HashSet<>();
        for (char c : a.toCharArray()) sa.add(c);
        for (char c : b.toCharArray()) sb.add(c);
        if (sa.isEmpty() || sb.isEmpty()) return 0.0;
        int inter = 0;
        for (char c : sa) if (sb.contains(c)) inter++;
        return 0.8 * 2.0 * inter / (sa.size() + sb.size());
    }

    /**
     * 证据名称清洗：只保留文种主干，去掉前导编号、尾部日期与份数/载体类噪声后缀。
     * 例：``借条 2013-04-18`` → ``借条``；``银行转账回单（11 笔）`` → ``银行转账回单``；
     * ``原告账户交易明细`` → ``账户交易明细``（方别另列、不拼进题名）。
     */
    static String cleanEvidenceName(String raw) {
        if (raw == null) return "";
        // 证据清单截图的 OCR 常把「学/医」识别成繁体（「出生医學证明」）；清单展开发生在
        // cleanPieceTitles 之后，必须在本路径单独繁转简，否则繁体名会绕过件题名清洗落表。
        String s = TitleSplitter.normalizeTraditional(raw).replace('\u3000', ' ').trim();
        if (s.isEmpty()) return "";
        // 「证据12」编号位置不稳（可能整体在名称列、也可能被 OCR 拆开），全局去掉
        s = EVIDENCE_NUMBER.matcher(s).replaceFirst("");
        s = EVIDENCE_LEADING_NO.matcher(s).replaceFirst("");
        s = EVIDENCE_LEADING_DIGIT.matcher(s).replaceFirst("");
        // 前导「第二笔/第三份」必须在「去残留第」之前，否则「第」会被先吃掉
        s = EVIDENCE_LEADING_SEQ.matcher(s).replaceFirst("");
        s = EVIDENCE_TRAILING_DATE.matcher(s).replaceFirst("");
        s = EVIDENCE_TRAILING_CN_DATE.matcher(s).replaceFirst("");
        // 循环剥离尾部噪声括注（支持「（复印件）（共3页）」这类连续括注）
        while (true) {
            Matcher m = EVIDENCE_NOISE_PAREN.matcher(s);
            if (!m.find()) break;
            if (!isEvidenceNoiseParen(m.group(1).trim())) break;
            s = s.substring(0, m.start()).trim();
        }
        Matcher tail = EVIDENCE_NOISE_TAIL.matcher(s);
        s = tail.replaceFirst("").trim();
        // 去残留的编号片段（「号」「第」「:」）与紧跟中文的裸数字（「1利息结算清单」）
        s = EVIDENCE_LEADING_RESIDUE.matcher(s).replaceFirst("");
        s = EVIDENCE_LEADING_BARE_DIGIT.matcher(s).replaceFirst("");
        s = EVIDENCE_LEADING_PARTY.matcher(s).replaceFirst("");
        // 前导书名号（「《借条》」「《律师函》及邮寄凭证」）只是引用符号，去掉；
        // 内嵌的《》保留给长名称提取（「…号《民事判决》」靠它取书名并补全为「民事判决书」）
        if (s.startsWith("《")) {
            s = s.replace("《", "").replace("》", "");
        }
        s = s.replace("台帐", "台账");
        s = s.replaceAll("\\s+", "").trim();
        if (s.isEmpty()) return s;
        // 微信截图优先归并：尾部括注/标题常是聊天对象或群名，不能被当成「保留型括注」
        s = normalizeWechatEvidence(s);
        // 组合名 / 保留型括注：语义本身有意义，整体保留，不进入长名称提取
        if (isCompositeEvidenceName(s) || hasKeptParen(s)) return s;
        // 描述型长名称：提取文种主干（去主体/日期/定语），短名称不受影响
        if (s.length() >= EVIDENCE_LONG_NAME) {
            String breed = extractLongEvidenceBreed(s);
            if (breed != null && !breed.isEmpty()) s = breed;
        }
        // 归一后再检查一次：提取出的「微信群记录」等仍应归并
        s = normalizeWechatEvidence(s);
        // 清洗后只剩符号/数字（「*×」「5」「——」）的不是文种，判无效由调用方兜底
        if (!isUsableEvidenceName(s)) return "";
        return s.trim();
    }

    /** 名称是否可用作文种：至少 2 个字符且含中文（排除「*×」「5」这类 OCR 残片）。 */
    private static boolean isUsableEvidenceName(String s) {
        if (s == null) return false;
        String t = s.replaceAll("\\s+", "");
        if (t.length() < 2) return false;
        for (char c : t.toCharArray()) {
            if (c >= '\u4e00' && c <= '\u9fff') return true;
        }
        return false;
    }

    /** 经过括注剥离后仍有尾部括注 = 保留型括注（如「催收记录（短信、微信、通话）」）。 */
    private static boolean hasKeptParen(String s) {
        return EVIDENCE_NOISE_PAREN.matcher(s).find();
    }

    /** 组合名：含「及/和/与」，且左侧以文种词结尾、右侧含文种词 → 整体保留。 */
    private static boolean isCompositeEvidenceName(String s) {
        for (String conj : EVIDENCE_CONJUNCTIONS) {
            int idx = s.indexOf(conj);
            while (idx > 0 && idx < s.length() - 1) {
                if (endsWithBreed(s.substring(0, idx)) && containsBreed(s.substring(idx + 1))) {
                    return true;
                }
                idx = s.indexOf(conj, idx + 1);
            }
        }
        return false;
    }

    private static boolean endsWithBreed(String text) {
        for (String word : EVIDENCE_BREED_WORDS) {
            if (text.endsWith(word)) return true;
        }
        return false;
    }

    private static boolean containsBreed(String text) {
        for (String word : EVIDENCE_BREED_WORDS) {
            if (text.contains(word)) return true;
        }
        return false;
    }

    /**
     * 描述型长名称 → 文种主干。依次：去「第N笔」/「关于」/全文日期/「于」开头 →
     * 《…》取书名并补全 → 去前导主体 → 取最后一个「的」之后 → 取第一个顿号/「以及」前 →
     * 去尾部载体词。结果只有泛词（记录/情况…）时回退原名，宁可长也不碎。
     */
    private static String extractLongEvidenceBreed(String s) {
        String base = EVIDENCE_LEADING_SEQ.matcher(s).replaceFirst("");
        base = EVIDENCE_LONG_ABOUT.matcher(base).replaceFirst("");
        base = EVIDENCE_LONG_DATE.matcher(base).replaceAll("");
        base = EVIDENCE_LONG_AT.matcher(base).replaceFirst("");
        base = base.replaceAll("\\s+", "").trim();
        if (base.isEmpty()) return s;

        Matcher book = EVIDENCE_BOOK_TITLE.matcher(base);
        if (book.find()) return completeBookTitle(book.group(1).trim());

        String t = EVIDENCE_LONG_SUBJECT.matcher(base).replaceFirst("");
        t = EVIDENCE_LONG_PUNCT.matcher(t).replaceFirst("").trim();
        if (t.isEmpty()) return base;

        int lastDe = t.lastIndexOf('的');
        String tail = (lastDe >= 0 && lastDe < t.length() - 1) ? t.substring(lastDe + 1) : t;
        for (String sep : new String[]{"以及", "、", "，"}) {
            int i = tail.indexOf(sep);
            if (i > 0) tail = tail.substring(0, i);
        }
        tail = EVIDENCE_LONG_CARRIER_TAIL.matcher(tail).replaceFirst("").trim();
        if (tail.length() <= 1 || EVIDENCE_GENERIC_WORDS.contains(tail)) return base;
        return tail;
    }

    private static String completeBookTitle(String inner) {
        if (inner.endsWith("判决") || inner.endsWith("裁定")
                || inner.endsWith("决定") || inner.endsWith("调解")) {
            return inner + "书";
        }
        return inner;
    }

    /**
     * 微信截图归并：含「微信」且含聊天/记录/群/截图，且不含短信/通话/顿号/支付/转账
     * → 统一为「微信聊天记录」（去掉括注里的人名/群名）。支付类凭证不归一。
     */
    private static String normalizeWechatEvidence(String s) {
        if (!s.contains("微信")) return s;
        if (s.contains("短信") || s.contains("通话") || s.contains("、")
                || s.contains("支付") || s.contains("转账") || s.contains("红包")) {
            return s;
        }
        if (s.contains("聊天") || s.contains("记录") || s.contains("群") || s.contains("截图")) {
            return "微信聊天记录";
        }
        return s;
    }

    private static boolean isEvidenceNoiseParen(String inner) {
        if (inner.isEmpty()) return true;
        if (EVIDENCE_QUANTITY.matcher(inner).matches()) return true;
        for (String word : EVIDENCE_NOISE_WORDS) {
            if (inner.contains(word)) return true;
        }
        return false;
    }

    /** 清单页题名归一：``原告证据目录（续）`` → ``证据目录``；缺失时兜底「证据目录」。 */
    static String normalizeEvidenceListTitle(String title) {
        String t = TitleSplitter.normalizeTraditional(title == null ? "" : title)
                .replaceAll("[\\s\\u3000]", "");
        t = t.replaceAll("[（(]\\s*续\\s*[)）]", "");
        if (t.isEmpty()) return "证据目录";
        if (t.contains("证据材料目录") || t.contains("证据目录") || t.contains("举证目录")) {
            return "证据目录";
        }
        if (t.contains("证据材料清单") || t.contains("证据清单")) {
            return "证据清单";
        }
        return t;
    }

    /** 方别由清单标题推断（方别只作属性，不拼进题名）。 */
    private static void applyEvidenceParty(TitleSplitter.Piece piece, String listTitle) {
        String side = evidenceSideOf(listTitle);
        if (side != null) piece.partySide = side;
    }

    /** 从清单标题认方别；认不出返回 null。 */
    private static String evidenceSideOf(String listTitle) {
        String t = listTitle == null ? "" : listTitle.replaceAll("[\\s\\u3000]", "");
        if (t.contains("被上诉人")) return "被上诉人";
        if (t.contains("上诉人")) return "上诉人";
        if (t.contains("被申请人")) return "被申请人";
        if (t.contains("申请人")) return "申请人";
        if (t.contains("原告")) return "原告";
        if (t.contains("被告")) return "被告";
        if (t.contains("第三人")) return "第三人";
        return null;
    }

    /**
     * 清单内材料的兜底三级类别：清单里的材料就是该方的举证材料。
     * 只对客户词表存在的三方（原告/被告/第三人）成立；其他方别（上诉人/申请人…）返回空。
     */
    private static String evidenceMaterialCategory(String side) {
        if ("原告".equals(side) || "被告".equals(side) || "第三人".equals(side)) {
            return side + "举证材料";
        }
        return "";
    }

    /** 从 AIMP 给出的三级材料类别前缀取方别（「原告身份证明、…」→ 原告）；认不出返回 null。 */
    private static String sideFromCategory(String level3) {
        String t = level3 == null ? "" : level3.trim();
        if (t.startsWith("原告")) return "原告";
        if (t.startsWith("被告")) return "被告";
        if (t.startsWith("第三人")) return "第三人";
        return null;
    }

    /**
     * 解析卷级 {@code party_roles} JSON（{@code {"原告":["吴敏"],"被告":["郑海涛"]}}）。
     * 与 VolumeSummary 内部口径一致；用于「责任者 → 当事人名单」比对。
     */
    private static Map<String, List<String>> partyRoleMap(String json) {
        Map<String, List<String>> roles = new LinkedHashMap<>();
        if (json == null || json.trim().isEmpty()) return roles;
        try {
            JsonNode node = mapper.readTree(json);
            if (node == null || !node.isObject()) return roles;
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                String role = e.getKey() == null ? "" : e.getKey().trim();
                JsonNode arr = e.getValue();
                if (role.isEmpty() || arr == null || !arr.isArray()) continue;
                List<String> names = roles.computeIfAbsent(role, k -> new ArrayList<>());
                for (JsonNode n : arr) {
                    String name = n.asText("").trim();
                    if (!name.isEmpty() && !names.contains(name)) names.add(name);
                }
            }
        } catch (Exception e) {
            logger.debug("party_roles 不是合法 JSON，已忽略: {}", json);
        }
        return roles;
    }

    /**
     * 汇总全卷页级 {@code party_roles}，得到「原告/被告/第三人 → 姓名」名单。
     *
     * <p>证据清单分件发生在卷级汇总之前，拿不到最终列；若只看封面，封面漏掉的当事人
     * （实测 HN02 被告公司）会导致清单方别判错。这里把每页角色栏按「页」计票：
     * 同一姓名命中多个方别时取页数多的；平票视为歧义、不猜。
     */
    private static Map<String, List<String>> aggregatedPartyRoleMap(
            List<Map<String, String>> pageValues) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (pageValues == null || pageValues.isEmpty()) return result;
        // 姓名 → (方别 → 出现页数)
        Map<String, Map<String, Integer>> votes = new LinkedHashMap<>();
        for (Map<String, String> values : pageValues) {
            if (values == null) continue;
            String json = values.get("party_roles");
            if (json == null || json.trim().isEmpty()) continue;
            Map<String, List<String>> raw = partyRoleMap(json);
            Set<String> countedOnPage = new HashSet<>();
            for (Map.Entry<String, List<String>> e : raw.entrySet()) {
                String bucket = partyRoleBucket(e.getKey());
                if (bucket == null) continue;
                for (String name : e.getValue()) {
                    String key = bucket + "\u0000" + name;
                    if (!countedOnPage.add(key)) continue;
                    votes.computeIfAbsent(name, k -> new LinkedHashMap<>())
                            .merge(bucket, 1, Integer::sum);
                }
            }
        }
        for (Map.Entry<String, Map<String, Integer>> e : votes.entrySet()) {
            String best = null;
            int bestCount = 0;
            boolean tie = false;
            for (Map.Entry<String, Integer> v : e.getValue().entrySet()) {
                if (v.getValue() > bestCount) {
                    best = v.getKey();
                    bestCount = v.getValue();
                    tie = false;
                } else if (v.getValue() == bestCount) {
                    tie = true;
                }
            }
            if (best != null && !tie) {
                result.computeIfAbsent(best, k -> new ArrayList<>()).add(e.getKey());
            }
        }
        return result;
    }

    /** 角色名归一到客户词表的三种方别；不在任何方别顺序里的角色返回 null。 */
    private static String partyRoleBucket(String role) {
        if (role == null) return null;
        String r = role.trim();
        if (PLAINTIFF_ROLE_ORDER.contains(r)) return "原告";
        if (DEFENDANT_ROLE_ORDER.contains(r)) return "被告";
        if (THIRD_ROLE_ORDER.contains(r)) return "第三人";
        return null;
    }

    /** 责任者文本拆成可比对的姓名片段（OCR 常把「姓名，单位」串在一起）。 */
    private static List<String> responsiblePartyTokens(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null) return tokens;
        for (String part : text.split("[，,、；;\\s]+")) {
            String token = part.trim();
            if (token.length() >= 2) tokens.add(token);
        }
        return tokens;
    }

    /**
     * 责任者命中卷级当事人名单（精确或容错）→ 原告/被告/第三人。
     * 同一姓名同时命中多个角色时返回 null（原始角色栏可能有噪声，交由件数/众数裁决）。
     */
    private static String sideOfResponsibleParty(String text, Map<String, List<String>> roles) {
        if (roles == null || roles.isEmpty()) return null;
        Set<String> matchedRoles = new LinkedHashSet<>();
        for (String token : responsiblePartyTokens(text)) {
            for (String role : new String[]{"原告", "被告", "第三人"}) {
                for (String name : roles.getOrDefault(role, Collections.emptyList())) {
                    if (samePartyName(token, name)) {
                        matchedRoles.add(role);
                        break;
                    }
                }
            }
        }
        return matchedRoles.size() == 1 ? matchedRoles.iterator().next() : null;
    }

    /**
     * 当事人名是否同一：OCR 常把公司名中的一个字认错（「闽建」→「间建」）。
     * 短名（2–3 字人名）不放宽容错，避免「张敏/李敏」误配；4–7 字允许 1 字差异，
     * 8 字以上长机构名允许 2 字差异。
     */
    private static boolean samePartyName(String a, String b) {
        if (a == null || b == null) return false;
        String x = a.trim();
        String y = b.trim();
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.equals(y) || x.contains(y) || y.contains(x)) return true;
        // 统一容错规则（4–7 容 1、8+ 容 2）收口在 VolumeEntityRegistry，各处不再各写一套
        return VolumeEntityRegistry.withinTolerance(x, y);
    }

    /**
     * 清单内材料页责任者众数 → 方别。清单页本身 OCR 出错时（「吴敏」识别成「员敏」），
     * 证据页的责任者出现频次更稳；平票或都未命中返回 null（宁空勿错）。
     */
    private static String sideByResponsiblePartyMode(List<Map<String, String>> pageValues,
                                                     int start, int pages,
                                                     Map<String, List<String>> roles) {
        if (pageValues == null || roles == null || roles.isEmpty()) return null;
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = start; i < start + pages && i < pageValues.size(); i++) {
            Map<String, String> values = pageValues.get(i);
            if (values == null) continue;
            String side = sideOfResponsibleParty(values.get("responsible_party"), roles);
            if (side != null) counts.merge(side, 1, Integer::sum);
        }
        String best = null;
        int bestCount = 0;
        boolean tie = false;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
                tie = false;
            } else if (e.getValue() == bestCount) {
                tie = true;
            }
        }
        return tie ? null : best;
    }

    /** 在 [start, start+pages) 内取第一个可用页级标题（去空白、须是可用文种）。 */
    private static String firstUsablePageTitle(List<String> titles, int start, int pages) {
        if (titles == null) return "";
        for (int k = start; k < start + pages && k < titles.size(); k++) {
            String t = titles.get(k);
            if (t == null) continue;
            t = TitleSplitter.normalizeTraditional(t).replaceAll("\\s+", "");
            if (isPlausiblePaperTitle(t)) return t;
        }
        return "";
    }

    /** 页级题名是否像纸面标题：排除正文残片（句读/书名号）、纯日期与两字杂串。 */
    private static boolean isPlausiblePaperTitle(String t) {
        if (!isUsableEvidenceName(t)) return false;
        for (char c : "，。；：、！？《》【】".toCharArray()) {
            if (t.indexOf(c) >= 0) return false;
        }
        if (t.matches("[\\d\\-/:：年月日.]+")) return false;
        // 两字题名必须是词表文种（「借条」「传票」），否则「月二」「从未」这类正文残片会混入
        return t.length() > 2 || endsWithBreed(t);
    }

    /** 分件题名清单（跳过空题名），供卷级裁决类规则使用 */
    private static List<String> pieceTitles(List<TitleSplitter.Piece> pieces) {
        List<String> titles = new ArrayList<>();
        for (TitleSplitter.Piece p : pieces) {
            if (p.title != null && !p.title.trim().isEmpty()) {
                titles.add(p.title.trim());
            }
        }
        return titles;
    }

    /**
     * 卷级审级的程序性证据：卷内出现**二审法院制作**的程序文书（题名含「二审」，
     * 如二审受理案件通知书、二审应诉通知书）时，本案审级只能是二审。原审法院
     * 判决书等前审材料会使页级多数票偏向"一审"，故程序性证据优先。
     * 民事上诉状、上诉案件移送书（存根）只说明发生过上诉/移送，一审卷同样可能有，
     * 不足以判定本案审级，不能单独作为证据；题名含「原审」的件也不算。
     *
     * @return "二审" 存在二审法院程序文书；null 无该证据（调用方回落多数票）
     */
    static String proceduralTrialLevel(List<String> pieceTitles) {
        if (pieceTitles == null) return null;
        for (String title : pieceTitles) {
            if (title == null || title.contains("原审")) continue;
            if (title.contains("二审")) return "二审";
        }
        return null;
    }

    /**
     * 一审法院制作的立案程序文书题名。二审卷同样会附一审判决书等前审材料，但不会有
     * 「受理案件通知书」「应诉通知书」「举证通知书」这类一审立案三件套——它们是一审
     * 立案时由一审法院制作并送达当事人的。故缺二审程序证据时据此判定本案为一审。
     *
     * @return "一审" 存在一审立案文书；null 无该证据
     */
    static String firstInstanceTrialLevel(List<String> pieceTitles) {
        if (pieceTitles == null) return null;
        for (String title : pieceTitles) {
            if (title == null || title.contains("原审") || title.contains("一审")) continue;
            if (title.contains("受理案件通知书") || title.contains("应诉通知书")
                    || title.contains("举证通知书")) {
                return "一审";
            }
        }
        return null;
    }

    /**
     * 卷级审级：卷内可能同时含前审（一审）与本案（二审）案号——上诉需附一审判决书、
     * 上诉案件移送函等前审材料，按页推断会得到"一审"。按出现次数取多数，可稳定得到本案审级。
     *
     * @return 出现次数最多的审级；无审级要素或无有效值时返回 null
     */
    private static String majorityTrialLevel(List<Map<String, String>> pageValues) {
        Map<String, Integer> counts = new HashMap<>();
        for (Map<String, String> values : pageValues) {
            if (values == null) continue;
            String level = values.get("shenji");
            if (level != null && !level.trim().isEmpty()) {
                counts.merge(level.trim(), 1, Integer::sum);
            }
        }
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                bestCount = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    /** 是否诉讼类档案（人民法院诉讼档案／人民检察院诉讼档案等以"诉讼档案"结尾的二级类别） */
    private static boolean isLitigationArchive(Task task) {
        String sub = task.archiveSubCategory;
        return sub != null && sub.trim().endsWith("诉讼档案");
    }

    /**
     * 页与页之间是否彼此独立——独立即可按页并发提交、且不传页间上下文。
     *
     * 诉讼档案恒为真。其余门类默认真（按 extraction.pageConcurrency 路并发），
     * 关掉「文书档案页级并发」开关（extraction.documentPagesIndependent，高级设置里可勾）
     * 才退回逐页串行 + 传前序页要素。
     *
     * 默认打开是 2026-10-15 A/B 实测后的取舍：同一 WS 三卷 18 页，并发 33s vs 串行 70s
     * （≈2.1×），且分件与件级取值逐件一致。代价是 buildPageContext 不再传前序页要素，
     * 「要素只出现在非件首页」的多页件存在质量风险，待更大样本回归后再考虑改进方案。
     * 下设的并发分支与 buildPageContext 必须共用本判定，否则会出现"并发提交却仍传上下文"
     * 或"串行却丢了上下文"的不一致。
     */
    private static boolean isPageIndependent(Task task) {
        return isLitigationArchive(task)
                || ExtractionConfigStore.getBoolean("extraction.documentPagesIndependent", true);
    }

    private String buildPreviousExtractions(List<Map<String, String>> pageValues,
                                           List<Map<String, Double>> pageConfidences) {
        if (pageValues == null || pageValues.isEmpty()) return null;
        ArrayNode arr = mapper.createArrayNode();
        for (int i = 0; i < pageValues.size(); i++) {
            Map<String, String> values = pageValues.get(i);
            if (values == null || values.isEmpty()) continue;
            Map<String, Double> confs = pageConfidences != null && i < pageConfidences.size()
                    ? pageConfidences.get(i) : null;
            ObjectNode elements = mapper.createObjectNode();
            for (Map.Entry<String, String> e : values.entrySet()) {
                String v = e.getValue();
                if (v == null || v.trim().isEmpty()) continue;
                ObjectNode node = elements.putObject(e.getKey()).put("value", v);
                Double conf = confs == null ? null : confs.get(e.getKey());
                if (conf != null) node.put("confidence", conf);
            }
            if (elements.size() == 0) continue;
            ObjectNode pageNode = mapper.createObjectNode();
            pageNode.put("page_index", i + 1);
            pageNode.set("elements", elements);
            arr.add(pageNode);
        }
        return arr.size() == 0 ? null : arr.toString();
    }

    /**
     * @param fileName 该行对应的具体文件名（PDF 模式为单个 PDF 文件名）；整目录成件时为 null，
     *                 前端据此把「文件夹路径 + 文件名」拼成可直达的文件资源
     * @param candidates 各要素在页级的取值候选（AIMP 要素 key 维度），用于建立单元格到页的定位关联
     */
    private void appendUnitRow(Task task, Project project, UnitScanner.Volume unit, String pieceNo,
                               String fileName, TitleSplitter.Piece piece, Map<String, String> values,
                               String remark, Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                               Map<String, AimpLlmClient.ElementCandidate> winners) {
        String status;
        if (values == null) {
            status = "失败";
            if (remark == null || remark.isEmpty()) remark = "提取失败";
        } else if (remark != null && !remark.isEmpty()) {
            status = "部分成功";
        } else {
            status = "成功";
        }
        // 案卷级项目固定写入「卷内」表，避免用户切换 sheet 后把行写进「卷级」表
        ColumnModel columnModel = task.innerSheet != null ? task.innerSheet.columnModel : project.columnModel;
        Row row = new Row(columnModel.getMaxCellIndex() + 1);
        String responsibleParty = get(values, "responsible_party");
        // 无署名材料（证物处理单等表格）：本身没有责任者栏，留空，不取正文提到的当事人／机关名
        if (isNoResponsibleAuthorPiece(piece.title)) {
            responsibleParty = "";
        }
        String documentDate = normalizeDate(get(values, "date"));
        // 证件类件（身份证、户口簿、营业执照等）：证面上的签发日期不是文书形成日期，
        // 著录它会把整卷起始时间拉到证件签发那年，故该件成文日期留空（见 docs 3.4 决定五）
        if (isCertificatePiece(piece.title)) {
            documentDate = "";
        }
        // 件号在调用前已按“文件名解析 + 卷内去重”分配好
        if (task.template == ExtractionTemplate.BATCH_TITLE_VOLUME) {
            put(columnModel, row, "案卷号", unit.name);
            put(columnModel, row, "件号", pieceNo);
            put(columnModel, row, "起止页号", piece.pageRangeLabel());
        } else {
            put(columnModel, row, "文件夹名", unit.name);
            put(columnModel, row, "件号", pieceNo);
        }
        put(columnModel, row, "页数", piece.pageCount());
        // 题名保留三级名（模型给出的规范条项名）；四级件名（方别+当事人+文种）另起一列，供客户模板渲染
        // 落表前统一繁转简：各写回路径（模型题名 / 证据清单展开 / 方别合成）任一漏清洗时兜底，
        // 避免同一文种在表里出现「出生医学证明 / 出生医學证明」两种写法。
        put(columnModel, row, "题名", TitleSplitter.normalizeTraditional(piece.title == null ? "" : piece.title));
        ensureInnerColumn(columnModel, "四级题名");
        put(columnModel, row, "四级题名",
                TitleSplitter.normalizeTraditional(PartyTitleComposer.displayTitle(piece)));
        // 三级「材料类别」：AIMP 归桶结果（客户词表口径）；空表示未给出，下游回退本地词表分类
        ensureInnerColumn(columnModel, "材料类别");
        put(columnModel, row, "材料类别",
                TitleSplitter.normalizeTraditional(piece.level3Title == null ? "" : piece.level3Title));
        put(columnModel, row, "责任者", responsibleParty);
        put(columnModel, row, "文号", get(values, "document_number"));
        put(columnModel, row, "成文日期", documentDate);
        put(columnModel, row, "文件名", fileName == null ? "" : fileName);
        put(columnModel, row, ExtractionTemplate.FOLDER_PATH_COLUMN, unit.path);
        put(columnModel, row, "提取状态", status);
        put(columnModel, row, "备注", remark == null ? "" : remark);
        for (CustomElementType ce : task.customElements) {
            if (!ce.isInclude()) continue;
            // 案卷模板下卷级要素只在「卷级」表出列（见 docs 3.4），卷内表没有该列；文件级单表模板不受影响
            if (task.innerSheet != null && ExtractionTemplate.isVolumeLevelElement(ce.getKey())) continue;
            put(columnModel, row, ce.getName(), get(values, ce.getKey()));
        }
        // 案卷模板的件名照录件首页题名（整目录成件模板则取首个非空题名），只有案卷模板需要对齐定位
        if (task.template == ExtractionTemplate.BATCH_TITLE_VOLUME) {
            prioritizePieceTitle(candidates, piece, unit);
        }
        // 胜出标记必须在**最终值全部算完之后**统一判定：值被规范化/清空/合成时不得打 `w`，
        // 否则角标会把「已改写值」的质量当成「当前值」的质量
        Map<String, String> finalValues = new LinkedHashMap<>();
        finalValues.put("responsible_party", responsibleParty);
        finalValues.put("document_number", get(values, "document_number"));
        finalValues.put("date", documentDate);
        finalValues.put("title", piece.title);
        for (CustomElementType ce : task.customElements) {
            if (!ce.isInclude()) continue;
            if (task.innerSheet != null && ExtractionTemplate.isVolumeLevelElement(ce.getKey())) continue;
            finalValues.put(ce.getKey(), get(values, ce.getKey()));
        }
        // 题名只在「件名 = 件首页页级题名」时打标；PDF 逐件路径的候选页号是 PDF 内部页号，
        // 与件起始页口径不同，故只按值匹配
        Map<String, Integer> pageConstraints = new HashMap<>();
        if (task.template == ExtractionTemplate.BATCH_TITLE_VOLUME && !unit.pdfMode && piece != null) {
            pageConstraints.put("title", piece.startPage);
        }
        markWinners(candidates, winners, finalValues, pageConstraints);
        int rowIndex = appendRow(task, project, row);
        ObjectNode pieceStart = pieceStartNode(unit, piece);
        accumulateVolumeSummary(task, unit, piece, responsibleParty, documentDate, values,
                candidates, pieceStart, rowIndex);
        recordPageMap(task, rowIndex, candidates, pieceStart);
        recordPiecePages(task, rowIndex, unit, piece, fileName);
        // 每落一行就刷新内存中的页映射：前端在任务进行中轮询时也能定位到正确页。
        // 此前只在每 SAVE_EVERY_ROWS 行落盘时顺带刷新，中间态缺一段映射，前端点击会退化为
        // "第 1 页"（实测：第一卷已出结果、第二卷仍在提取时，第一卷中段各件点击均回到第一页，
        // 两卷都提完、映射补齐后再点又正常）。这里只更新内存元数据，落盘仍按批量进行。
        flushPageMap(task);
    }

    private void accumulateVolumeSummary(Task task, UnitScanner.Volume unit, TitleSplitter.Piece piece,
                                         String responsibleParty, String documentDate,
                                         Map<String, String> values,
                                         Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                                         ObjectNode pieceStart, int rowIndex) {
        if (task.summarySheet == null) return;
        VolumeSummary summary = task.volumeSummaries.get(unit.name);
        if (summary == null) {
            summary = new VolumeSummary(unit.name, unit.path);
            task.volumeSummaries.put(unit.name, summary);
        }
        // 记下本卷第 1 页文件名：首件首页信息缺失时用它兜底，保证卷级行仍能点回一页
        if (summary.firstPageFileName == null && unit.pages != null && !unit.pages.isEmpty()) {
            summary.firstPageFileName = new File(unit.pages.get(0)).getName();
        }
        summary.add(responsibleParty, documentDate, piece.pageCount(), piece.title,
                values, candidates, pieceStart, rowIndex);
    }

    /** 把该行各抽取要素的候选页按列名写入项目 metadata，供前端点击单元格时定位到取值所在页 */
    private void recordPageMap(Task task, int rowIndex,
                               Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                               ObjectNode pieceStart) {
        ObjectNode rowNode = mapper.createObjectNode();
        if (candidates != null && !candidates.isEmpty()) {
            recordCandidates(rowNode, candidates, "responsible_party", "责任者");
            recordCandidates(rowNode, candidates, "document_number", "文号");
            recordCandidates(rowNode, candidates, "date", "成文日期");
            recordCandidates(rowNode, candidates, "title", "题名");
            for (CustomElementType ce : task.customElements) {
                // 卷级要素在「卷级」表出列，卷内行不再建立它们的页定位（见 docs 3.4）
                if (!ce.isInclude()) continue;
                if (task.innerSheet != null && ExtractionTemplate.isVolumeLevelElement(ce.getKey())) continue;
                recordCandidates(rowNode, candidates, ce.getKey(), ce.getName());
            }
        }
        // 件首页与要素候选分开存：提取失败的件没有要素候选，但仍应能点击定位到件首页
        if (pieceStart != null) {
            rowNode.set(PIECE_START_KEY, pieceStart);
        }
        if (rowNode.size() == 0) return;
        synchronized (task.pageMap) {
            task.pageMap.set(String.valueOf(rowIndex), rowNode);
        }
    }

    /**
     * 登记本件的逐页清单（见 {@link #PIECE_PAGES_KEY}）。
     *
     * <p>图片模式按卷内自然序切片，文件名取真实文件名（含扩展名）；PDF 模式一件即一份 PDF，
     * {@code pageIndex} 是卷内全局页序、{@code filePage} 是 PDF 文件内页序。</p>
     */
    private void recordPiecePages(Task task, int rowIndex, UnitScanner.Volume unit,
                                  TitleSplitter.Piece piece, String fileName) {
        if (unit == null || piece == null) return;
        ArrayNode arr = mapper.createArrayNode();
        if (unit.pdfMode) {
            for (int i = piece.startPage; i <= piece.endPage; i++) {
                ObjectNode n = arr.addObject();
                n.put("fileName", fileName == null ? "" : fileName);
                n.put("pageIndex", i);
                n.put("filePage", i - piece.startPage + 1);
            }
        } else {
            for (int i = piece.startPage; i <= piece.endPage; i++) {
                int idx = i - 1;
                if (idx < 0 || idx >= unit.pages.size()) continue;
                ObjectNode n = arr.addObject();
                n.put("fileName", new File(unit.pages.get(idx)).getName());
                n.put("pageIndex", i);
                Integer no = idx < unit.pageNos.size() ? unit.pageNos.get(idx) : null;
                if (no != null) n.put("pageNo", no);
            }
        }
        if (arr.size() == 0) return;
        synchronized (task.pageMap) {
            ObjectNode root;
            JsonNode node = task.pageMap.get(PIECE_PAGES_KEY);
            if (node instanceof ObjectNode) {
                root = (ObjectNode) node;
            } else {
                root = mapper.createObjectNode();
                task.pageMap.set(PIECE_PAGES_KEY, root);
            }
            root.set(String.valueOf(rowIndex), arr);
        }
    }

    /**
     * 该件首页在页映射中的节点（{v,p,f}）。整目录成件的图片批次按件起始页取到对应文件名，
     * 供前端点击「要素以外的行」时定位到件首页。PDF 模式每行本就是一个 PDF 文件、件起始页是
     * 卷内全局页号（与 PDF 内部页号不同），前端已按「文件名」列定位，故不生成。
     */
    private static ObjectNode pieceStartNode(UnitScanner.Volume unit, TitleSplitter.Piece piece) {
        if (unit.pdfMode || piece == null) return null;
        int start = piece.startPage;
        if (start < 1 || start > unit.pages.size()) return null;
        ObjectNode node = mapper.createObjectNode();
        node.put("v", "件首页");
        node.put("p", start);
        node.put("f", new File(unit.pages.get(start - 1)).getName());
        return node;
    }

    private static void recordCandidates(ObjectNode rowNode,
                                         Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                                         String key, String columnName) {
        List<AimpLlmClient.ElementCandidate> list = candidates.get(key);
        if (list == null || list.isEmpty()) return;
        writeCandidates(rowNode, columnName, list);
    }

    /**
     * 为一列的各候选确定**唯一**胜出标记（`w`）：该候选就是写入单元格的取值来源。
     *
     * <p>判定只看「最终值」：值被规范化（日期归一、当事人规范化）、清空（身份证明清责任者、
     * 笔录类清文号、证件类日期留空）或由卷级模型合成时，候选值与最终值不再逐字相同，
     * 自然不打标——质量不再适用于当前值。另要求候选本身有质量可展示，否则打标也无法呈现，
     * 合成题名（质量为 null）因此不会被误标。
     *
     * @param winners 择优阶段记录的胜出候选（对象引用，与 candidates 同批），用于同值多条时择优
     * @param pageConstraints 按列的页号约束（题名要求落在件首页）
     */
    private static void markWinners(Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                                    Map<String, AimpLlmClient.ElementCandidate> winners,
                                    Map<String, String> finalValues,
                                    Map<String, Integer> pageConstraints) {
        if (candidates == null || candidates.isEmpty()) return;
        for (Map.Entry<String, List<AimpLlmClient.ElementCandidate>> e : candidates.entrySet()) {
            List<AimpLlmClient.ElementCandidate> list = e.getValue();
            if (list == null || list.isEmpty()) continue;
            for (AimpLlmClient.ElementCandidate c : list) c.winner = null;
            String key = e.getKey();
            String target = finalValues == null ? null : finalValues.get(key);
            if (target == null || target.trim().isEmpty()) continue;
            Integer requiredPage = pageConstraints == null ? null : pageConstraints.get(key);
            AimpLlmClient.ElementCandidate matched = null;
            AimpLlmClient.ElementCandidate preferred = winners == null ? null : winners.get(key);
            if (isUsableWinner(preferred, target, requiredPage)) {
                matched = preferred;
            } else {
                for (AimpLlmClient.ElementCandidate c : list) {
                    if (isUsableWinner(c, target, requiredPage)) {
                        matched = c;
                        break;
                    }
                }
            }
            if (matched != null) matched.winner = true;
        }
    }

    /** 候选可作胜出标记：值逐字等于最终值、本身有质量、且满足该列的页号约束。 */
    private static boolean isUsableWinner(AimpLlmClient.ElementCandidate c, String target,
                                          Integer requiredPage) {
        if (c == null || c.value == null || !c.value.equals(target)) return false;
        if (c.qualityScore == null && (c.qualityFlags == null || c.qualityFlags.isEmpty())) return false;
        return requiredPage == null || c.page == requiredPage;
    }

    /**
     * 把候选页列表写成前端可读的 `[{v:取值, c:置信度, p:页码, f:文件名}]` 数组。
     *
     * 写入前按页号升序排序：页级抽取是 4 路并发，结果回收顺序随各批完成先后变化，
     * 若直接按回收顺序写入，同一卷两次跑的候选顺序会不同（取值相同、次序不同），
     * 让「取值所在页」与件级择优产生无意义抖动。排序后同一卷的页映射逐字段可复现。
     */
    private static void writeCandidates(ObjectNode rowNode, String columnName,
                                        List<AimpLlmClient.ElementCandidate> list) {
        ArrayNode arr = rowNode.putArray(columnName);
        List<AimpLlmClient.ElementCandidate> sorted = new ArrayList<>(list);
        sorted.sort(Comparator.comparingInt(c -> c.page));
        for (AimpLlmClient.ElementCandidate c : sorted) {
            ObjectNode node = arr.addObject();
            node.put("v", c.value);
            if (c.confidence != null) node.put("c", c.confidence);
            node.put("p", c.page);
            if (c.fileName != null) node.put("f", c.fileName);
            // 抽取质量（可选，只增字段）：空 flags 省略，减少 pageMap 体积
            if (c.qualityScore != null) node.put("q", c.qualityScore);
            if (c.qualityFlags != null && !c.qualityFlags.isEmpty()) {
                ArrayNode flags = node.putArray("qf");
                for (String f : c.qualityFlags) flags.add(f);
            }
            // 页内结构特征（可选）：反馈样本据此携带位置特征，OR 不再用片段反算
            if (c.qualityFeatures != null && c.qualityFeatures.isObject()) {
                node.set("feat", c.qualityFeatures);
            }
            // 胜出标记：每列最多一条，前端据此取质量而不做文本比对
            if (c.winner != null && c.winner) node.put("w", 1);
        }
    }

    /**
     * 整目录成件的图片批次：给候选页补上该页对应的文件名。
     * 目录列举接口按字典序返回，与扫描时的自然序不一致，前端按文件名定位才可靠。
     *
     * <p>原地补 {@code fileName} 而不重建候选：{@link MergedElements#winners} 持有的是同一批
     * 对象引用，重建会让「择优胜出」与最终候选脱钩，`w` 标记随之丢失。
     */
    private static Map<String, List<AimpLlmClient.ElementCandidate>> withFileNames(
            Map<String, List<AimpLlmClient.ElementCandidate>> candidates, List<String> pages) {
        Map<String, List<AimpLlmClient.ElementCandidate>> named = new HashMap<>();
        if (candidates == null) return named;
        for (Map.Entry<String, List<AimpLlmClient.ElementCandidate>> e : candidates.entrySet()) {
            List<AimpLlmClient.ElementCandidate> list = new ArrayList<>();
            for (AimpLlmClient.ElementCandidate c : e.getValue()) {
                int index = c.page - 1;
                c.fileName = index >= 0 && index < pages.size()
                        ? new File(pages.get(index)).getName() : null;
                list.add(c);
            }
            named.put(e.getKey(), list);
        }
        return named;
    }

    /**
     * 把「题名」的默认定位页固定为件首页。
     *
     * 件名照录件首页的页级题名（见 expand_volume_pieces），定位也必须回到件首页；但件内第 2 页起
     * 识别出的其它标题（后续材料页、证件页、附件页）置信度可能更高，会把它挤到候选列表后面，
     * 前端点击题名于是跳到了后续页——实测 SZ05-2025-M1-4821 的 0023-0024「被告举证材料」点题名
     * 跳到了 0024（题名候选首位成了 0024 上的"轴承样品提交说明"）、0009-0012「被告身份证明」
     * 跳到了 0012。件首页没有题名候选时（件名由卷级模型兜底，如按当事人切出的「原告身份证明」）
     * 补一条，保证定位仍落在件首页。
     */
    private static void prioritizePieceTitle(
            Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
            TitleSplitter.Piece piece, UnitScanner.Volume unit) {
        if (candidates == null || piece == null || unit.pdfMode) return;
        List<AimpLlmClient.ElementCandidate> titles = candidates.get("title");
        if (titles == null) titles = new ArrayList<>();
        for (int i = 1; i < titles.size(); i++) {
            if (titles.get(i).page == piece.startPage) {
                titles.add(0, titles.remove(i));
                candidates.put("title", titles);
                return;
            }
        }
        if (!titles.isEmpty() && titles.get(0).page == piece.startPage) return;
        String title = piece.title == null ? "" : piece.title.trim();
        if (title.isEmpty()) return;
        int index = piece.startPage - 1;
        String fileName = index >= 0 && index < unit.pages.size()
                ? new File(unit.pages.get(index)).getName() : null;
        titles.add(0, new AimpLlmClient.ElementCandidate(title, null, piece.startPage, fileName));
        candidates.put("title", titles);
    }

    /**
     * 把本项目的卷级要素列（key + 显示名）写入项目 metadata，供结果接口给卷级行补
     * {@code missingFields}。只记「本模板实际生成了列」的卷级要素；单表项目（无卷级表）不记。
     */
    private void persistVolumeFieldList(Task task, Project project) {
        if (task.summarySheet == null || project.getMetadata() == null) return;
        ArrayNode fields = mapper.createArrayNode();
        for (CustomElementType ce : task.customElements) {
            if (ce == null || !ce.isInclude() || !ExtractionTemplate.isVolumeLevelElement(ce.getKey())) {
                continue;
            }
            ObjectNode n = fields.addObject();
            n.put("key", ce.getKey());
            n.put("name", ce.getName());
        }
        project.getMetadata().setCustomMetadata(VOLUME_FIELDS_KEY, fields.toString());
        ProjectManager.singleton.ensureProjectSaved(task.projectId);
    }

    /**
     * 续跑时把项目里已有的页映射载入本次任务的内存页映射。
     *
     * <p>页映射（要素取值所在页 + 页型）以「表内行号」为键：续跑不清行，行号与上次一致，故历史卷
     * 的映射可直接沿用；否则本任务只含新跑卷的键，落盘时会把历史卷的定位信息整体覆盖掉
     * （表现为已完成卷的单元格点不动）。
     */
    private void restorePageMap(Task task, Project project) {
        if (!task.resume || project.getMetadata() == null) return;
        Object stored = project.getMetadata().getCustomMetadata(PAGE_MAP_KEY);
        if (!(stored instanceof String) || ((String) stored).isEmpty()) return;
        try {
            JsonNode node = mapper.readTree((String) stored);
            if (!node.isObject()) return;
            synchronized (task.pageMap) {
                task.pageMap.removeAll();
                task.pageMap.setAll((ObjectNode) node);
            }
        } catch (Exception e) {
            logger.warn("续跑载入既有页映射失败，已忽略", e);
        }
    }

    /**
     * 自愈：清掉某卷在项目里留下的「半截行」。
     *
     * <p>中断只会落在两处：整卷已登记为完成（{@code completedUnits} 有它，行完整），或某卷跑到一半。
     * 后者若恰在写行途中被强杀，项目里会留下该卷的一部分行；续跑时这卷要重跑一遍，不清理就会出
     * 重复件。残留行总在表的尾部（行按卷序追加），故无需重排页映射——删掉尾部这些行及其页映射键即可。
     */
    private void pruneUnitRows(Task task, Project project, String unitName) {
        if (!task.resume) return;
        List<Row> rows = task.innerSheet != null ? task.innerSheet.rows : project.rows;
        ColumnModel columnModel = task.innerSheet != null ? task.innerSheet.columnModel : project.columnModel;
        Column caseNoColumn = columnModel.getColumnByName("案卷号");
        if (caseNoColumn == null) return;
        int cellIndex = caseNoColumn.getCellIndex();
        int removedFrom = Integer.MAX_VALUE;
        for (int i = rows.size() - 1; i >= 0; i--) {
            Object v = rows.get(i).getCellValue(cellIndex);
            if (v == null || !unitName.equals(String.valueOf(v))) break;   // 行按卷序追加，遇上别的卷即止
            rows.remove(i);
            removedFrom = i;
        }
        if (removedFrom == Integer.MAX_VALUE) return;
        synchronized (task.pageMap) {
            List<String> stale = new ArrayList<>();
            for (Iterator<String> it = task.pageMap.fieldNames(); it.hasNext(); ) {
                String key = it.next();
                if (key.startsWith("__")) continue;      // 保留键（页型等）与行无关，不动
                try {
                    if (Integer.parseInt(key) >= removedFrom) stale.add(key);
                } catch (NumberFormatException ignored) {
                    // 非纯行号键（卷级行的键带表前缀），走下面的卷级分支处理
                }
            }
            for (String key : stale) task.pageMap.remove(key);
        }
        // 卷级表同理：未写完的卷级行也在尾部，其页映射键带表前缀
        SheetData summarySheet = task.summarySheet;
        if (summarySheet == null) return;
        Column summaryCaseNo = summarySheet.columnModel.getColumnByName("案卷号");
        if (summaryCaseNo == null) return;
        int summaryCellIndex = summaryCaseNo.getCellIndex();
        for (int i = summarySheet.rows.size() - 1; i >= 0; i--) {
            Object v = summarySheet.rows.get(i).getCellValue(summaryCellIndex);
            if (v == null || !unitName.equals(String.valueOf(v))) break;
            summarySheet.rows.remove(i);
            task.pageMap.remove(SUMMARY_PAGE_MAP_PREFIX + i);
        }
    }

    private int appendRow(Task task, Project project, Row row) {
        synchronized (rowLock) {
            List<Row> targetRows = task.innerSheet != null ? task.innerSheet.rows : project.rows;
            int rowIndex = targetRows.size();
            targetRows.add(row);
            task.rowsAppended++;
            if (++rowsSinceSave >= SAVE_EVERY_ROWS) {
                rowsSinceSave = 0;
                flushPageMap(task);
                saveProject(task);
            }
            return rowIndex;
        }
    }

    private void flushPageMap(Task task) {
        synchronized (task.pageMap) {
            if (task.pageMap.size() == 0) return;
            Project project = ProjectManager.singleton.getProject(task.projectId);
            if (project == null) return;
            project.getMetadata().setCustomMetadata(PAGE_MAP_KEY, task.pageMap.toString());
        }
    }

    private void saveProject(Task task) {
        try {
            rebuildVolumeSummary(task);
            // 卷级行的页映射是在 rebuildVolumeSummary 里才生成的，必须再 flush 一次把它同步进
            // 项目 metadata 后再落盘；否则落盘的仍是上一轮快照——调用方都是「先 flush 再
            // saveProject」，本轮新生成的卷级键（尤其是最后一卷）会整批丢失，表现为「卷级」
            // 表所有单元格点击都定位不到页。
            flushPageMap(task);
            ProjectManager.singleton.ensureProjectSaved(task.projectId);
        } catch (Exception e) {
            logger.warn("Failed to save project {}", task.projectId, e);
        }
    }

    /**
     * 按累加器维护卷级汇总表：本任务跑到的卷，其行「有则就地覆盖、无则追加」，值随件级汇总实时
     * 更新（长卷中途多次落盘，不会把半卷的汇总冻住）。
     *
     * <p>不再像以前那样整表清空重建：续跑时项目里存着上次运行留下的历史卷级行，而本任务的累加器
     * 只装了本次跑的卷（跳过的卷不在其中），整表重建会把历史卷级行全部抹掉。
     */
    void rebuildVolumeSummary(Task task) {
        SheetData summarySheet = task.summarySheet;
        if (summarySheet == null) return;
        ColumnModel columnModel = summarySheet.columnModel;
        List<Row> rows = summarySheet.rows;
        for (VolumeSummary summary : task.volumeSummaries.values()) {
            // 先按件级汇总落定卷级要素，卷级题名依赖其中的当事人、案由、审级
            summary.resolveElements();
            // 结案方式须由结案文书承载：卷内没有判决书/裁定书/调解书/结案登记表时，
            // 整卷尚未结案（随案/在办卷），页级误抽的「判决」「调解」等按无依据处理
            if (!summary.hasClosingDocument()) {
                summary.volumeElements.remove("jiean_fangshi");
            } else {
                // 卷面没有结案方式栏目时，按卷内结案文书的文种补齐（只填空值）
                summary.inferClosingMethod();
            }
            Row row = new Row(columnModel.getMaxCellIndex() + 1);
            put(columnModel, row, "案卷号", summary.caseNo);
            put(columnModel, row, "题名", summary.volumeTitle());
            // 案卷级只著录主要责任者（DA/T 18—2022 8.1.1.2）：本卷立卷法院；
            // 识别不出立卷法院时退回卷内各件责任者全集，避免整列留空
            String court = summary.volumeCourt();
            put(columnModel, row, "责任者", court != null ? court
                    : String.join("，", summary.responsibleParties));
            put(columnModel, row, "起始时间", summary.minDate == null ? "" : summary.minDate);
            put(columnModel, row, "终止时间", summary.maxDate == null ? "" : summary.maxDate);
            put(columnModel, row, "总页数", summary.totalPages);
            put(columnModel, row, "卷内文件份数", summary.pieceCount);
            put(columnModel, row, ExtractionTemplate.FOLDER_PATH_COLUMN, summary.folderPath);
            // 卷级要素列：整卷同值，缺值留空（如密级、保管期限页面无字样时）
            for (CustomElementType ce : task.customElements) {
                if (!ce.isInclude() || !ExtractionTemplate.isVolumeLevelElement(ce.getKey())) continue;
                String value = summary.volumeElements.get(ce.getKey());
                put(columnModel, row, ce.getName(), value == null ? "" : value);
            }
            int at = findSummaryRowIndex(rows, columnModel, summary.caseNo);
            int rowIndex = at >= 0 ? at : rows.size();
            recordSummaryPageMap(task, rowIndex, summary);
            if (at >= 0) {
                rows.set(at, row);
            } else {
                rows.add(row);
            }
            // 卷级名单已落定：把该卷各件的「原告」「被告」写回卷内表（幂等，可重复刷新）
            applyPiecePartyColumns(task, summary);
        }
    }

    /**
     * 件级「原告」「被告」「第三人」「代理人」回填：卷级名单落定后，按「该件内出现过的姓名」
     * 判定所属方/是否参与。
     *
     * <p>列若未由模板自定义要素创建，按需补建后再回填——件级名单是定制规则
     * {@code {角色}}/{@code {责任者}} 的取数依据，缺列时「询问笔录」这类责任者写成法院名的
     * 材料无法判定归属，题名只能拼出法院名。只在确有取值可判时建列，无卷级名单的卷不会凭空
     * 多出空列。</p>
     */
    private void applyPiecePartyColumns(Task task, VolumeSummary summary) {
        if (task.innerSheet == null) return;
        ColumnModel columnModel = task.innerSheet.columnModel;
        List<Row> rows = task.innerSheet.rows;
        boolean hasParty = false;
        boolean hasThirdAgent = false;
        for (int piece : summary.pieceRowIndexes().keySet()) {
            if (isFilled(summary.piecePlaintiffsOf(piece)) || isFilled(summary.pieceDefendantsOf(piece))) {
                hasParty = true;
            }
            if (isFilled(summary.pieceThirdsOf(piece)) || isFilled(summary.pieceAgentsOf(piece))) {
                hasThirdAgent = true;
            }
            if (hasParty && hasThirdAgent) break;
        }
        if (!hasParty && !hasThirdAgent) return;
        if (hasParty) {
            ensureInnerColumn(columnModel, "原告");
            ensureInnerColumn(columnModel, "被告");
        }
        if (hasThirdAgent) {
            ensureInnerColumn(columnModel, "第三人");
            ensureInnerColumn(columnModel, "代理人");
        }
        for (Map.Entry<Integer, Integer> e : summary.pieceRowIndexes().entrySet()) {
            int rowIndex = e.getValue();
            if (rowIndex < 0 || rowIndex >= rows.size()) continue;
            Row row = rows.get(rowIndex);
            if (hasParty) {
                put(columnModel, row, "原告", summary.piecePlaintiffsOf(e.getKey()));
                put(columnModel, row, "被告", summary.pieceDefendantsOf(e.getKey()));
            }
            if (hasThirdAgent) {
                put(columnModel, row, "第三人", summary.pieceThirdsOf(e.getKey()));
                put(columnModel, row, "代理人", summary.pieceAgentsOf(e.getKey()));
            }
        }
    }

    /**
     * 卷内表补建列：追加在末尾（新的 cellIndex），不影响既有列的取值与位置。
     * 已存在（模板自定义要素创建）时直接复用。
     */
    private static void ensureInnerColumn(ColumnModel columnModel, String name) {
        if (columnModel.getColumnByName(name) != null) return;
        try {
            columnModel.addColumn(-1, new Column(columnModel.allocateNewCellIndex(), name), false);
            columnModel.update();
            logger.info("卷内表补建件级列「{}」", name);
        } catch (ModelException e) {
            logger.warn("卷内表补建列「{}」失败", name, e);
        }
    }

    private static boolean isFilled(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** 卷级表里该卷所在的行号；没有则 -1（本任务此前未写过该卷的卷级行） */
    private static int findSummaryRowIndex(List<Row> rows, ColumnModel columnModel, String caseNo) {
        Column column = columnModel.getColumnByName("案卷号");
        if (column == null) return -1;
        int cellIndex = column.getCellIndex();
        for (int i = 0; i < rows.size(); i++) {
            Object v = rows.get(i).getCellValue(cellIndex);
            if (v != null && caseNo.equals(String.valueOf(v))) return i;
        }
        return -1;
    }

    /**
     * 把「卷级」表该行各要素的来源页写入页映射，键为「表id:行号」——两张表行号都从 0 起，
     * 不加前缀会与「卷内」行互相串页。前端按当前活动表选键，点击行为与卷内一致：
     * 要素列跳到该取值第一个来源页，其余来源页在面板底部以页签列出；非要素列跳到本卷首件首页。
     */
    private void recordSummaryPageMap(Task task, int rowIndex, VolumeSummary summary) {
        ObjectNode rowNode = mapper.createObjectNode();
        for (CustomElementType ce : task.customElements) {
            if (!ce.isInclude() || !ExtractionTemplate.isVolumeLevelElement(ce.getKey())) continue;
            List<AimpLlmClient.ElementCandidate> list = summary.pageSourcesFor(ce.getKey());
            if (list.isEmpty()) continue;
            writeCandidates(rowNode, ce.getName(), list);
        }
        // 起始／终止时间：点回取到该成文日期的那几页，而不是笼统跳到本卷首件首页
        List<AimpLlmClient.ElementCandidate> startSources = summary.dateSourcesFor(summary.minDate);
        if (!startSources.isEmpty()) {
            writeCandidates(rowNode, "起始时间", startSources);
        }
        List<AimpLlmClient.ElementCandidate> endSources = summary.dateSourcesFor(summary.maxDate);
        if (!endSources.isEmpty()) {
            writeCandidates(rowNode, "终止时间", endSources);
        }
        // 行级兜底页：优先本卷首件首页；缺失（PDF 模式等）时退到本卷第 1 页。没有它，
        // 该卷级行任何单元格都点不动——前端取不到要素候选时正是靠这一项回到卷首页。
        ObjectNode rowStart = summary.firstPieceStart;
        if (rowStart == null && summary.firstPageFileName != null) {
            rowStart = mapper.createObjectNode();
            rowStart.put("v", "卷首页");
            rowStart.put("p", 1);
            rowStart.put("f", summary.firstPageFileName);
        }
        if (rowStart != null) {
            rowNode.set(PIECE_START_KEY, rowStart);
        }
        if (rowNode.size() == 0) return;
        synchronized (task.pageMap) {
            task.pageMap.set(SUMMARY_PAGE_MAP_PREFIX + rowIndex, rowNode);
        }
    }

    private void put(ColumnModel columnModel, Row row, String columnName, java.io.Serializable value) {
        Column column = columnModel.getColumnByName(columnName);
        if (column != null) {
            row.setCell(column.getCellIndex(), new Cell(value, null));
        }
    }

    private String get(Map<String, String> values, String key) {
        if (values == null) return "";
        String v = values.get(key);
        return v == null ? "" : v;
    }

    private String firstNonEmpty(List<String> titles) {
        for (String t : titles) {
            if (t != null && !t.trim().isEmpty()) return t.trim();
        }
        return "";
    }

    static Map<String, String> accumulate(List<Map<String, String>> pageValues) {
        return accumulateByConfidence(pageValues, null).values;
    }

    /** 跨页累积结果：values 与 confidences 一一对应，且只保留达到置信度下限的要素 */
    static class MergedElements {
        final Map<String, String> values = new HashMap<>();
        final Map<String, Double> confidences = new HashMap<>();
        /** 各要素在各页的取值候选，首位为最终写入单元格的取值所在页 */
        final Map<String, List<AimpLlmClient.ElementCandidate>> candidates = new HashMap<>();
        /** 各要素择优胜出的候选对象引用（用于按最终值确定 pageMap 的 `w` 标记） */
        final Map<String, AimpLlmClient.ElementCandidate> winners = new HashMap<>();
        /** 成文日期取值的加权得分：日期按「文本位置档位 + 件内页位置」择优，需记住当前胜出分 */
        final Map<String, Double> dateScores = new HashMap<>();

        boolean isEmpty() {
            return values.isEmpty();
        }
    }

    /**
     * 跨页累积：同一要素取置信度最高的页面取值，低于 {@link #MIN_ELEMENT_CONFIDENCE}
     * 的取值视为幻觉（如顶部归档章乱码）直接丢弃，其余页面若置信度更高则覆盖。
     * 页面未返回置信度时按首个非空值保底，避免整列丢空。
     * 例外：成文日期不按模型自评置信度直接择优，而按「文本位置档位（AIMP 重估）+ 件内页位置加分」
     * 加权择优（见 isDateKey 处注释）。
     */
    static MergedElements accumulateByConfidence(List<Map<String, String>> pageValues,
                                                 List<Map<String, Double>> pageConfidences) {
        return accumulateByConfidence(pageValues, pageConfidences, 1);
    }

    /**
     * @param startPage 首个元素在所在件（文件夹 / PDF）内的 1 起页序，
     *                  案卷模板按件切分页区间时用它还原绝对页号
     */
    static MergedElements accumulateByConfidence(List<Map<String, String>> pageValues,
                                                 List<Map<String, Double>> pageConfidences,
                                                 int startPage) {
        return accumulateByConfidence(pageValues, pageConfidences, startPage, null, null, null);
    }

    /**
     * @param startPage 首个元素在所在件（文件夹 / PDF）内的 1 起页序，
     *                  案卷模板按件切分页区间时用它还原绝对页号
     * @param pageQualityScores 逐页的要素质量分（`quality_score`），与 {@code pageValues} 对齐；
     *                          旧 AIMP 或未开启校验器时传 null
     * @param pageQualityFlags  逐页的要素质量标记（`quality_flags`），与 {@code pageValues} 对齐
     * @param pageQualityFeatures 逐页的页内结构特征（`quality_features`，fv1），同上对齐
     */
    static MergedElements accumulateByConfidence(List<Map<String, String>> pageValues,
                                                 List<Map<String, Double>> pageConfidences,
                                                 int startPage,
                                                 List<Map<String, Double>> pageQualityScores,
                                                 List<Map<String, List<String>>> pageQualityFlags,
                                                 List<Map<String, JsonNode>> pageQualityFeatures) {
        MergedElements merged = new MergedElements();
        for (int i = 0; i < pageValues.size(); i++) {
            Map<String, String> pv = pageValues.get(i);
            if (pv == null) continue;
            Map<String, Double> pc = pageConfidences != null && i < pageConfidences.size()
                    ? pageConfidences.get(i) : null;
            Map<String, Double> qs = pageQualityScores != null && i < pageQualityScores.size()
                    ? pageQualityScores.get(i) : null;
            Map<String, List<String>> qf = pageQualityFlags != null && i < pageQualityFlags.size()
                    ? pageQualityFlags.get(i) : null;
            Map<String, JsonNode> qft = pageQualityFeatures != null && i < pageQualityFeatures.size()
                    ? pageQualityFeatures.get(i) : null;
            for (Map.Entry<String, String> e : pv.entrySet()) {
                String key = e.getKey();
                String v = e.getValue();
                if (v == null || v.trim().isEmpty()) continue;
                Double conf = pc == null ? null : pc.get(key);
                if (conf != null && conf < MIN_ELEMENT_CONFIDENCE) continue;
                AimpLlmClient.ElementCandidate candidate = new AimpLlmClient.ElementCandidate(
                        v.trim(), conf, startPage + i, null,
                        qs == null ? null : qs.get(key),
                        qf == null ? null : qf.get(key), null);
                candidate.qualityFeatures = qft == null ? null : qft.get(key);
                merged.candidates.computeIfAbsent(key, k -> new ArrayList<>()).add(candidate);
                if (isDateKey(key)) {
                    // 成文日期独立择优：置信度已由 AIMP 按「文本一致性 + 是否独立成行」重估为
                    // 高/中/低三档（落款与标题下方的日期独立成行 -> 高；正文中叙述的日期 -> 中；
                    // 原文无据的幻觉 -> 低），这里再叠加**件内页位置**加分：文书头尾的日期才是
                    // 成文日期，中部的多是叙述性日期（见 docs 3.4 决定七）。
                    double base = conf == null ? 0.5 : conf;
                    boolean edgePage = i == 0 || i == pageValues.size() - 1;
                    double score = base + (edgePage ? DATE_EDGE_PAGE_BONUS : 0.0);
                    Double bestScore = merged.dateScores.get(key);
                    if (bestScore == null || score > bestScore) {
                        merged.values.put(key, v.trim());
                        merged.dateScores.put(key, score);
                        merged.winners.put(key, candidate);
                        if (conf != null) {
                            merged.confidences.put(key, conf);
                        }
                    }
                    continue;
                }
                if (conf == null) {
                    if (!merged.values.containsKey(key)) {
                        merged.values.put(key, v.trim());
                        merged.winners.put(key, candidate);
                    }
                    continue;
                }
                Double best = merged.confidences.get(key);
                if (best == null || conf > best) {
                    merged.values.put(key, v.trim());
                    merged.confidences.put(key, conf);
                    merged.winners.put(key, candidate);
                }
            }
        }
        orderCandidates(merged.candidates, merged.values);
        return merged;
    }

    /** 成文日期的要素键：调用方侧统一为 date，模型偶尔回吐 issue_date */
    private static boolean isDateKey(String key) {
        return "date".equals(key) || "issue_date".equals(key);
    }

    /** 只保留最终写入单元格的要素的候选页 */
    private static Map<String, List<AimpLlmClient.ElementCandidate>> filterCandidates(
            Map<String, List<AimpLlmClient.ElementCandidate>> candidates, Map<String, String> winners) {
        Map<String, List<AimpLlmClient.ElementCandidate>> kept = new HashMap<>();
        if (candidates == null || winners == null) return kept;
        for (Map.Entry<String, List<AimpLlmClient.ElementCandidate>> e : candidates.entrySet()) {
            if (!winners.containsKey(e.getKey())) continue;
            List<AimpLlmClient.ElementCandidate> list = new ArrayList<>();
            for (AimpLlmClient.ElementCandidate c : e.getValue()) {
                if (c.confidence != null && c.confidence < MIN_ELEMENT_CONFIDENCE) continue;
                list.add(c);
            }
            if (!list.isEmpty()) kept.put(e.getKey(), list);
        }
        orderCandidates(kept, winners);
        return kept;
    }

    /** 候选页按置信度降序，并把最终写入单元格的取值提到最前，作为前端默认定位页 */
    private static void orderCandidates(Map<String, List<AimpLlmClient.ElementCandidate>> candidates,
                                        Map<String, String> winners) {
        for (Map.Entry<String, List<AimpLlmClient.ElementCandidate>> e : candidates.entrySet()) {
            List<AimpLlmClient.ElementCandidate> list = e.getValue();
            list.sort((a, b) -> Double.compare(confidenceOf(b), confidenceOf(a)));
            String winner = winners == null ? null : winners.get(e.getKey());
            if (winner == null) continue;
            for (int i = 0; i < list.size(); i++) {
                if (winner.equals(list.get(i).value)) {
                    if (i > 0) list.add(0, list.remove(i));
                    break;
                }
            }
        }
    }

    private static double confidenceOf(AimpLlmClient.ElementCandidate candidate) {
        return candidate.confidence == null ? -1d : candidate.confidence;
    }

    /** 单次多页结果（AIMP 内部已按置信度选优）同样丢弃低置信度要素 */
    static Map<String, String> filterLowConfidence(Map<String, String> values, Map<String, Double> confidences) {
        if (values == null || values.isEmpty() || confidences == null || confidences.isEmpty()) return values;
        Map<String, String> kept = new HashMap<>(values);
        kept.keySet().removeIf(k -> {
            Double c = confidences.get(k);
            return c != null && c < MIN_ELEMENT_CONFIDENCE;
        });
        return kept;
    }

    /** 件内含多个文件时补件内序号，便于区分同一件中的第几个 PDF */
    private String fileLabel(String fileName, int index, int total) {
        return total > 1 ? fileName + "（第 " + index + "/" + total + " 个）" : fileName;
    }

    /**
     * 分配件号：优先取文件名中「从后往前的 3 位、0 开头的数字子串」
     * （如 "立鼎行发（2024-004）号.pdf" → "004"）；
     * 取不到、或与该案卷/文件夹内已用件号冲突时，以「前一件号」为基准追加 -1、-2 … 递增。
     *
     * @param used 当前案卷/文件夹内已占用的件号，调用方维护
     * @param lastPieceNo 当前案卷/文件夹内上一件最终使用的件号，无则为 null
     */
    private String allocatePieceNumber(String fileName, Set<String> used, String lastPieceNo) {
        String candidate = extractTrailingZeroPrefixed3(fileName);
        if (candidate != null && !used.contains(candidate)) {
            used.add(candidate);
            return candidate;
        }
        String base = lastPieceNo != null
                ? stripConflictSuffix(lastPieceNo) : String.format("%03d", used.size() + 1);
        // 首件无前一件可参照时，直接用顺序号，不再叠加冲突后缀
        if (!used.contains(base)) {
            used.add(base);
            return base;
        }
        for (int n = 1; n < 10000; n++) {
            String alt = base + "-" + n;
            if (!used.contains(alt)) {
                used.add(alt);
                return alt;
            }
        }
        String fallback = String.format("%03d", used.size() + 1);
        used.add(fallback);
        return fallback;
    }

    /**
     * 从文件名末尾方向找出第一个「0 开头的数字串」，取其末 3 位，找不到返回 null。
     * 例：{@code 立鼎行发（2024-004）号.pdf → 004}、{@code 001-关于2024年清明节的放假通知.pdf → 001}。
     * 只认「以 0 开头」的连续数字段，是为了避开年份等非件号数字（如 {@code 2024} 中的 {@code 024}）。
     */
    static String extractTrailingZeroPrefixed3(String fileName) {
        if (fileName == null) return null;
        int cursor = fileName.length();
        while (cursor > 0) {
            int end = cursor;
            while (end > 0 && !isAsciiDigit(fileName.charAt(end - 1))) end--;
            if (end == 0) return null;
            int start = end;
            while (start > 0 && isAsciiDigit(fileName.charAt(start - 1))) start--;
            if (end - start >= 3 && fileName.charAt(start) == '0') {
                return fileName.substring(end - 3, end);
            }
            cursor = start;
        }
        return null;
    }

    /** 去掉冲突后缀（"-1"、"-2" …），让连续冲突在同一基数上递增 */
    private static String stripConflictSuffix(String pieceNo) {
        int idx = pieceNo.lastIndexOf('-');
        if (idx <= 0) return pieceNo;
        String tail = pieceNo.substring(idx + 1);
        if (tail.isEmpty()) return pieceNo;
        for (int i = 0; i < tail.length(); i++) {
            if (!isAsciiDigit(tail.charAt(i))) return pieceNo;
        }
        return pieceNo.substring(0, idx);
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static String normalizeDate(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        try {
            Matcher m = Pattern.compile("(\\d{4})[年./-](\\d{1,2})[月./-](\\d{1,2})日?").matcher(s);
            if (m.find()) {
                return String.format("%04d%02d%02d", Integer.parseInt(m.group(1)),
                        Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            }
            m = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})$").matcher(s);
            if (m.matches()) {
                return s;
            }
        } catch (Exception ignored) {
        }
        return s;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void fail(Task task, String message) {
        task.status = STATUS_FAILED;
        task.message = message;
        ExtractionTaskRegistry.updateStatus(task.projectId, STATUS_FAILED, message);
        flushPageMap(task);
        saveProject(task);
        logger.warn("Batch extraction task failed: projectId={}, message={}", task.projectId, message);
    }
}
