package org.openrefine.extensions.files.importer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.testng.annotations.Test;

/**
 * 证据清单引导的举证材料叠分件：名称清洗与融合门控的单元测试。
 *
 * <p>只测纯函数（清洗/题名归一）与「清单 → 件序列」的融合结果，不依赖 AIMP 或真实卷宗。</p>
 */
public class EvidenceListSplitTest {

    @Test
    public void cleanEvidenceNameStripsDateAndQuantitySuffix() {
        assertEquals(BatchExtractionManager.cleanEvidenceName("借条 2013-04-18"), "借条");
        assertEquals(BatchExtractionManager.cleanEvidenceName("收条 2014年11月12日"), "收条");
        assertEquals(BatchExtractionManager.cleanEvidenceName("银行转账回单（11 笔）"), "银行转账回单");
        assertEquals(BatchExtractionManager.cleanEvidenceName("证人证言（三份）"), "证人证言");
        assertEquals(BatchExtractionManager.cleanEvidenceName("证据1：借条（复印件）"), "借条");
        assertEquals(BatchExtractionManager.cleanEvidenceName("原告账户交易明细"), "账户交易明细");
        // OCR 把编号拆进名称列 / 丢失日期分隔符
        assertEquals(BatchExtractionManager.cleanEvidenceName("号 证据1 借条 2013-04-18"), "借条");
        assertEquals(BatchExtractionManager.cleanEvidenceName("证据3 借条 2014 03-25"), "借条");
        assertEquals(BatchExtractionManager.cleanEvidenceName("1 利息结算清单"), "利息结算清单");
        // 有意义的括注（非数量/载体说明）保留
        assertEquals(BatchExtractionManager.cleanEvidenceName("催收记录（短信、微信、通话）"),
                "催收记录（短信、微信、通话）");
    }

    @Test
    public void normalizeEvidenceListTitleMapsVariants() {
        assertEquals(BatchExtractionManager.normalizeEvidenceListTitle("原告证据目录（续）"), "证据目录");
        assertEquals(BatchExtractionManager.normalizeEvidenceListTitle("证据材料目录"), "证据目录");
        assertEquals(BatchExtractionManager.normalizeEvidenceListTitle("被告证据清单"), "证据清单");
        assertEquals(BatchExtractionManager.normalizeEvidenceListTitle(""), "证据目录");
    }

    @Test
    public void evidenceListReplacesPiecesWhenPageCountsClose() {
        // 6 页：0 清单（借条、收条、借条 各 1 页，按文种合并后借条 2 页、收条 1 页）
        UnitScanner.Volume unit = volume(6);
        AimpLlmClient.EvidenceList list = list("原告证据目录",
                row("借条 2013-04-18", 1), row("收条 2014-11-12", 1), row("借条 2013-09-06", 1));
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 4));                          // 既有件恰好铺满清单+材料
        pieces.add(piece(5, 6));                          // 清单之后的其他件

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", "收条", "其他", "其他"));

        assertEquals(out.size(), 4);
        assertEquals(out.get(0).title, "证据目录");
        assertEquals(out.get(0).startPage, 1);
        assertEquals(out.get(0).endPage, 1);
        assertEquals(out.get(1).title, "借条");           // 同文种按首次出现顺序合并
        assertEquals(out.get(1).startPage, 2);
        assertEquals(out.get(1).endPage, 3);
        assertEquals(out.get(2).title, "收条");
        assertEquals(out.get(2).startPage, 4);
        assertEquals(out.get(2).endPage, 4);
        assertEquals(out.get(3).startPage, 5);            // 叠外件原样保留
    }

    @Test
    public void evidenceListReordersGroupsToMatchPageTitles() {
        // 8 页：0 清单；清单顺序为「对账单(2) → 回单(3)」，但装订顺序是回单在前
        UnitScanner.Volume unit = volume(8);
        AimpLlmClient.EvidenceList list = list("原告证据目录",
                row("借款交付对账单", 2), row("银行转账回单", 3));
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null, null, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 6));
        pieces.add(piece(7, 8));

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists,
                titles("证据目录", "银行转账回单", "银行转账回单", "银行转账回单",
                        "借款交付对账单", "借款交付对账单", "其他", "其他"));

        assertEquals(out.get(1).title, "银行转账回单");    // 页级标签决定先后，纠正清单行序
        assertEquals(out.get(1).startPage, 2);
        assertEquals(out.get(1).endPage, 4);
        assertEquals(out.get(2).title, "借款交付对账单");
        assertEquals(out.get(2).startPage, 5);
        assertEquals(out.get(2).endPage, 6);
    }

    @Test
    public void evidenceListKeepsPiecesWhenBoundaryCrosses() {
        UnitScanner.Volume unit = volume(6);
        AimpLlmClient.EvidenceList list = list("原告证据目录",
                row("借条", 1), row("借条", 1), row("收条", 1));
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 5));                          // 跨越叠边界 → 不替换

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", "收条", "其他", "其他"));

        assertSame(out, pieces);
    }

    /** 微信截图无手写标题（页级 title 全空）：整叠不对齐，仍按清单页数并入一件。 */
    @Test
    public void mergesUntitledWechatByListWhenNoPageTitles() {
        UnitScanner.Volume unit = volume(3);
        AimpLlmClient.EvidenceList list = list("原告证据目录", row("微信聊天记录", 2));
        List<AimpLlmClient.EvidenceList> pageLists =
                Arrays.asList(list, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 3));                          // 页级把清单页+两页截图并成一件

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "", ""));

        assertEquals(out.size(), 2);
        assertEquals(out.get(1).title, "微信聊天记录");
        assertEquals(out.get(1).startPage, 2);
        assertEquals(out.get(1).endPage, 3);
    }

    /** 微信页无标题、同叠其他页有标题：仍替换，微信按清单区间成件，不被前一件吞掉。 */
    @Test
    public void mergesUntitledWechatEvenWhenOtherPagesTitled() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("原告证据目录",
                row("借条", 2), row("微信聊天记录", 1));
        List<AimpLlmClient.EvidenceList> pageLists =
                Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 4));                          // 页级把整叠（含无标题截图页）并成一件

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", ""));

        assertEquals(out.size(), 3);
        assertEquals(out.get(1).title, "借条");
        assertEquals(out.get(2).title, "微信聊天记录");
        assertEquals(out.get(2).startPage, 4);
        assertEquals(out.get(2).endPage, 4);
    }

    /** 清单分出的件必须带上 AIMP 映射的四级题名，材料类别统一落「X举证材料」。 */
    @Test
    public void evidencePiecesCarryLevel4AndLevel3FromAimp() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("原告证据目录", row("借条", 2), row("收条", 1));
        list.level4Title = "证据清单";
        list.level3Title = "原告举证材料";
        list.rows.get(0).level4Title = "借条";
        list.rows.get(0).level3Title = "原告举证材料";
        list.rows.get(1).level4Title = "收条";
        list.rows.get(1).level3Title = "原告举证材料";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 4));

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", "收条"));

        assertEquals(out.get(0).level4Title, "证据清单");
        assertEquals(out.get(0).level3Title, "原告举证材料");
        assertEquals(out.get(1).level4Title, "借条");
        assertEquals(out.get(1).level3Title, "原告举证材料");
        assertEquals(out.get(2).level4Title, "收条");
        assertEquals(out.get(2).level3Title, "原告举证材料");
    }

    /** 题名保留纸面原文：纸面标题与清单名不同时取纸面，四级题名仍取清单映射名。 */
    @Test
    public void evidencePieceTitlePrefersPaperTitleOverListName() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("原告证据目录", row("银行转账回单", 3));
        list.rows.get(0).level4Title = "银行转账回单";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 4));

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists,
                titles("证据目录", "电子回单", "电子回单", "电子回单"));

        assertEquals(out.get(1).title, "电子回单");
        assertEquals(out.get(1).level4Title, "银行转账回单");
    }

    /**
     * 清单标题认不出方别时，按所属件的方别落「X举证材料」——清单里的材料就是该方的举证材料
     * （2026-12-02 用户口径：清单内统一按方别命名，不再留空）。
     */
    @Test
    public void evidencePiecesInheritOwnerLevel3WhenListSideUnknown() {
        UnitScanner.Volume unit = volume(4);
        // 清单标题只有「证据目录」，行上的 level3 为空（AIMP 判定不了原告/被告）
        AimpLlmClient.EvidenceList list = list("证据目录", row("借条", 3));
        list.rows.get(0).level4Title = "借条";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        TitleSplitter.Piece owner = piece(1, 4);
        owner.title = "证据目录";
        owner.level3Title = "原告举证材料";
        owner.partySide = "原告";
        pieces.add(owner);

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", "借条"));

        assertEquals(out.get(0).level3Title, "原告举证材料");   // 清单件继承所属件类别
        assertEquals(out.get(0).partySide, "原告");
        assertEquals(out.get(1).level3Title, "原告举证材料");   // 清单内统一按方别落类别
        assertEquals(out.get(1).partySide, "原告");
        assertEquals(out.get(1).level4Title, "借条");
    }

    /** 标题只写「证据目录」时，用清单页「提交人：原告」栏解析出的方别落「原告举证材料」。 */
    @Test
    public void evidencePiecesUseListSubmitterPartyWhenTitleHasNoSide() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("证据目录", row("借条", 3));
        list.party = "原告";
        list.rows.get(0).level4Title = "借条";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        TitleSplitter.Piece owner = piece(1, 4);
        owner.title = "证据目录";
        pieces.add(owner);

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", "借条"));

        assertEquals(out.get(0).level3Title, "原告举证材料");
        assertEquals(out.get(1).level3Title, "原告举证材料");
    }

    /** 清单页责任者 OCR 出错、标题与提交人栏都判不出方别时，用材料页责任者众数比对当事人名单。 */
    @Test
    public void evidencePiecesUseResponsiblePartyModeWhenListPageOcrFails() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("证据目录", row("借条", 3));
        list.rows.get(0).level4Title = "借条";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 4));
        List<java.util.Map<String, String>> pageValues = new ArrayList<>();
        java.util.Map<String, String> p0 = new java.util.HashMap<>();
        p0.put("party_roles", "{\"原告\":[\"吴敏\"],\"被告\":[\"郑海涛\"]}");
        p0.put("responsible_party", "员敏");                 // 清单页 OCR 错字
        pageValues.add(p0);
        java.util.Map<String, String> p1 = new java.util.HashMap<>();
        p1.put("responsible_party", "吴敏，合肥市第三");
        pageValues.add(p1);
        java.util.Map<String, String> p2 = new java.util.HashMap<>();
        p2.put("responsible_party", "吴敏，合肥市第三十八中学");
        pageValues.add(p2);
        java.util.Map<String, String> p3 = new java.util.HashMap<>();
        p3.put("responsible_party", "郑海涛");
        pageValues.add(p3);

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", "借条"), pageValues);

        assertEquals(out.get(0).level3Title, "原告举证材料");
        assertEquals(out.get(1).level3Title, "原告举证材料");
        assertEquals(out.get(1).partySide, "原告");
    }

    /** 当事人名有 1 个 OCR 错字（闽建/间建）时仍能比对到原告，不被被告材料众数带偏。 */
    @Test
    public void evidencePiecesTolerateOcrTypoInPartyName() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("证据目录", row("中标通知书", 3));
        list.rows.get(0).level4Title = "中标通知书";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 4));
        List<java.util.Map<String, String>> pageValues = new ArrayList<>();
        java.util.Map<String, String> p0 = new java.util.HashMap<>();
        p0.put("party_roles", "{\"原告\":[\"福建间建第五建筑工程有限公司\"],"
                + "\"被告\":[\"福州榕城置业发展有限公司\"]}");
        p0.put("responsible_party", "福建闽建第五建筑工程有限公司");   // 清单页「闽/间」OCR 差异
        pageValues.add(p0);
        java.util.Map<String, String> p1 = new java.util.HashMap<>();
        p1.put("responsible_party", "福州榕城置业发展有限公司");
        pageValues.add(p1);
        java.util.Map<String, String> p2 = new java.util.HashMap<>();
        p2.put("responsible_party", "福州榕城置业发展有限公司");
        pageValues.add(p2);
        java.util.Map<String, String> p3 = new java.util.HashMap<>();
        p3.put("responsible_party", "福州榕城置业发展有限公司");
        pageValues.add(p3);

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "中标通知书", "中标通知书", "中标通知书"),
                pageValues);

        assertEquals(out.get(0).level3Title, "原告举证材料");
        assertEquals(out.get(1).level3Title, "原告举证材料");
        assertEquals(out.get(1).partySide, "原告");
    }

    /** 清单页责任者比相邻件更权威：被告提交的清单不能被前一件原告材料带成原告。 */
    @Test
    public void evidenceListPageResponsiblePartyBeatsOwnerSide() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("证据目录", row("交强险保单", 3));
        list.rows.get(0).level4Title = "交强险保单";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        TitleSplitter.Piece owner = piece(1, 4);
        owner.partySide = "原告";                 // 邻件是原告材料
        pieces.add(owner);
        List<java.util.Map<String, String>> pageValues = new ArrayList<>();
        for (int i = 0; i < 4; i++) pageValues.add(new java.util.HashMap<>());
        pageValues.get(0).put("party_roles",
                "{\"原告\":[\"刘桂香\"],\"被告\":[\"湖南湘江新区公共交通有限公司\"]}");
        pageValues.get(0).put("responsible_party", "湖南湘江新区公共交通有限公司");
        pageValues.get(1).put("responsible_party", "湖南湘江新区公共交通有限公司");
        pageValues.get(2).put("responsible_party", "湖南湘江新区公共交通有限公司");
        pageValues.get(3).put("responsible_party", "湖南湘江新区公共交通有限公司");

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "交强险保单", "交强险保单", "交强险保单"),
                pageValues);

        assertEquals(out.get(0).level3Title, "被告举证材料");
        assertEquals(out.get(1).level3Title, "被告举证材料");
        assertEquals(out.get(1).partySide, "被告");
    }

    /** 封面角色栏漏人/把同一名称列进两方时，用全卷角色栏按页计票裁决。 */
    @Test
    public void evidencePiecesResolvePartyFromWholeVolumeRoles() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("证据目录", row("交强险保单", 3));
        list.rows.get(0).level4Title = "交强险保单";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        TitleSplitter.Piece owner = piece(1, 4);
        owner.partySide = "原告";
        pieces.add(owner);
        List<java.util.Map<String, String>> pageValues = new ArrayList<>();
        for (int i = 0; i < 4; i++) pageValues.add(new java.util.HashMap<>());
        // 封面（第 1 页）把公司同时列进原告/被告；后续材料页只列被告
        pageValues.get(0).put("party_roles", "{\"原告\":[\"刘桂香\",\"湖南湘江新区公共交通有限公司\"],"
                + "\"被告\":[\"湖南湘江新区公共交通有限公司\"]}");
        pageValues.get(0).put("responsible_party", "湖南湘江新区公共交通有限公司");
        for (int i = 1; i < 4; i++) {
            pageValues.get(i).put("party_roles",
                    "{\"被告\":[\"湖南湘江新区公共交通有限公司\"]}");
            pageValues.get(i).put("responsible_party", "湖南湘江新区公共交通有限公司");
        }

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "交强险保单", "交强险保单", "交强险保单"),
                pageValues);

        assertEquals(out.get(1).level3Title, "被告举证材料");
        assertEquals(out.get(1).partySide, "被告");
    }

    /**
     * AIMP 未命中客户词表时会把 name_raw 原样回填到 level4Title；此时四级题名
     * 必须回退到清洗后的名称，不能把「证据4 收条 2014-11-12」这类序号+日期当四级题名。
     */
    @Test
    public void unmappedListLevel4FallsBackToCleanedName() {
        UnitScanner.Volume unit = volume(3);
        AimpLlmClient.EvidenceList list = list("证据目录", row("证据4 收条 2014-11-12", 2));
        list.rows.get(0).level4Title = "证据4 收条 2014-11-12";
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 3));

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "收条", "收条"));

        assertEquals(out.get(1).title, "收条");
        assertEquals(out.get(1).level4Title, "收条");
    }

    /**
     * 清单页与身份证等页被页级并成一件时，所属件的三级类别（身份证明）不能直接继承；
     * 只能借它的方别，类别按「该方举证材料」落——清单里的材料就是该方的举证材料。
     */
    @Test
    public void listMaterialCategoryUsesOwnerSideNotOwnerCategory() {
        UnitScanner.Volume unit = volume(4);
        AimpLlmClient.EvidenceList list = list("证据目录", row("借条", 3));
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        TitleSplitter.Piece owner = piece(1, 4);
        owner.title = "居民身份证";
        owner.level3Title = "原告身份证明、授权委托书、法定代表人身份证明";
        owner.partySide = null;   // AIMP 常只给带方别前缀的类别，partySide 为空
        pieces.add(owner);

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条", "借条"));

        assertEquals(out.get(0).level3Title, "原告举证材料");
        // 所属件三级是身份证明类别，但清单内材料一律按方别落「原告举证材料」
        assertEquals(out.get(1).level3Title, "原告举证材料");
    }

    /**
     * 清单内一律落「X举证材料」；清单外的件不靠邻居猜类别，保留 AIMP/词表给出的类别
     * （2026-12-02 用户口径）。
     */
    @Test
    public void listMaterialsUseSideCategoryWhileOutsidePiecesKeepTheirCategory() {
        UnitScanner.Volume unit = volume(6);
        AimpLlmClient.EvidenceList list = list("证据目录", row("借条", 3));
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null, null, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        TitleSplitter.Piece owner = piece(1, 4);
        owner.title = "证据目录";
        owner.partySide = "原告";
        pieces.add(owner);
        TitleSplitter.Piece account = piece(5, 5);
        account.title = "账户交易明细";
        account.level3Title = "原告身份证明、授权委托书、法定代表人身份证明";
        pieces.add(account);
        TitleSplitter.Piece household = piece(6, 6);
        household.title = "户籍信息查询单";
        household.level3Title = "被告身份证明、授权委托书、法定代表人身份证明";
        pieces.add(household);

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists,
                titles("证据目录", "借条", "借条", "借条", "账户交易明细", "户籍信息查询单"));

        assertEquals(out.get(0).level3Title, "原告举证材料");
        assertEquals(out.get(1).level3Title, "原告举证材料");
        assertEquals(out.get(2).level3Title, "原告身份证明、授权委托书、法定代表人身份证明");
        assertEquals(out.get(3).level3Title, "被告身份证明、授权委托书、法定代表人身份证明");
    }

    /** 清单件四级固定「证据清单」；清单内行名不可用 + 纸面无标题时用页级文种，绝不写「材料」。 */
    @Test
    public void evidenceTitleFallsBackToDocTypeNeverMaterial() {
        UnitScanner.Volume unit = volume(3);
        AimpLlmClient.EvidenceList list = list("证据目录", row("5", 2));   // 行名是不可用残片
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 3));
        List<java.util.Map<String, String>> pageValues = new ArrayList<>();
        pageValues.add(null);
        java.util.Map<String, String> p2 = new java.util.HashMap<>();
        p2.put("doc_type", "营业执照");
        pageValues.add(p2);
        pageValues.add(p2);

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "", ""), pageValues);

        assertEquals(out.get(0).level4Title, "证据清单");
        assertEquals(out.get(1).title, "营业执照");
        assertTrue(!"材料".equals(out.get(1).title));
    }

    /** AIMP 判定清单不可信（行数/表头不足）时，保持页级分件，不按清单切。 */
    @Test
    public void untrustedListDoesNotSplit() {
        UnitScanner.Volume unit = volume(3);
        AimpLlmClient.EvidenceList list = list("证据目录", row("借条", 2));
        list.trusted = false;
        List<AimpLlmClient.EvidenceList> pageLists = Arrays.asList(list, null, null);
        List<TitleSplitter.Piece> pieces = new ArrayList<>();
        pieces.add(piece(1, 3));

        List<TitleSplitter.Piece> out = BatchExtractionManager.applyEvidenceListSplit(
                pieces, unit, pageLists, titles("证据目录", "借条", "借条"));

        assertSame(out, pieces);
    }

    private static List<String> titles(String... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    private static UnitScanner.Volume volume(int pageCount) {
        UnitScanner.Volume v = new UnitScanner.Volume();
        v.numberedPages = true;
        for (int i = 0; i < pageCount; i++) {
            v.pages.add("page-" + (i + 1) + ".jpg");
            v.pageNos.add(i + 1);
        }
        return v;
    }

    private static TitleSplitter.Piece piece(int start, int end) {
        TitleSplitter.Piece p = new TitleSplitter.Piece();
        p.startPage = start;
        p.endPage = end;
        p.title = "旧件";
        return p;
    }

    private static AimpLlmClient.EvidenceRow row(String name, int pages) {
        AimpLlmClient.EvidenceRow r = new AimpLlmClient.EvidenceRow();
        r.nameRaw = name;
        r.pageCount = pages;
        return r;
    }

    private static AimpLlmClient.EvidenceList list(String title, AimpLlmClient.EvidenceRow... rows) {
        AimpLlmClient.EvidenceList l = new AimpLlmClient.EvidenceList();
        l.isList = true;
        l.title = title;
        l.rows = new ArrayList<>(Arrays.asList(rows));
        return l;
    }
}
