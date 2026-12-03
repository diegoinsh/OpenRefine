package org.openrefine.extensions.files.importer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import org.testng.annotations.Test;

/**
 * 证据清单「文种主干」规则层回归（cleanEvidenceName）。
 *
 * <p>覆盖 2026-12-01 用户给定的一组描述型长名称：清单行常写成
 * 「主体+时间+的+材料」或「关于…的通知」，原规则只处理「编号在头、日期在尾」的规整写法，
 * 会整句保留；本用例固化长名称提取与微信截图归并的期望输出。</p>
 */
public class EvidenceNameCleanTest {

    private static String clean(String raw) {
        return BatchExtractionManager.cleanEvidenceName(raw);
    }

    /** 用户给定的描述型长名称 → 文种主干。 */
    @Test
    public void extractsBreedFromDescriptiveLongNames() {
        assertEquals("微信聊天记录", clean("张三于原告工作人员李四2023年3月3日的微信记录"));
        assertEquals("会议通知",
                clean("原告于2022年3月3日着急临时股东会的会议通知邮件、微信以及通知文件"));
        assertEquals("临时股东会决议", clean("某公司2023年3月3日临时股东会决议"));
        assertEquals("微信聊天记录", clean("2023年3月3日董事会微信群记录"));
        assertEquals("微信聊天记录", clean("2023年2月3日完成印章证照移交的微信记录"));
        assertEquals("民事判决书",
                clean("某省某市某区人民法院（2024）某0132民初12123号《民事判决》"));
        assertEquals("企业登记信息", clean("某公司企业登记信息"));
        assertEquals("通知", clean("关于某公司办公地址变更的通知"));
        assertEquals("销售合同台账", clean("某公司销售合同台帐"));
        assertEquals("合同交易明细", clean("某公司合同交易明细"));
        assertEquals("查询情况",
                clean("某公司、某子公司被列入异常经营名录、列为被执行人和被限制高消费的查询情况"));
        assertEquals("律师代理费支付转账回单和发票", clean("第二笔律师代理费支付转账回单和发票"));
    }

    /** 只有泛词可用时回退原名，宁可长也不碎（已知不足，先固化行为）。 */
    @Test
    public void fallsBackWhenOnlyGenericWordLeft() {
        String raw = "某公司被强制执行以及张三作为登记的法定代表人被线稿的记录";
        assertEquals(raw, clean(raw));
    }

    /** 微信截图：括注里的聊天对象/群名不应产生多个碎件，统一归并为同一文种。 */
    @Test
    public void mergesWechatScreenshots() {
        assertEquals("微信聊天记录", clean("微信聊天记录（与张三）"));
        assertEquals("微信聊天记录", clean("微信聊天记录（与李四）"));
        assertEquals("微信聊天记录", clean("微信聊天记录（公司股东群）"));
        assertEquals("微信聊天记录", clean("微信记录（2024年3月）"));
        // 支付类凭证不是聊天记录，不归一
        assertEquals("微信支付转账电子凭证", clean("微信支付转账电子凭证"));
    }

    /** 不回归：原有规整清单行的行为保持不变。 */
    @Test
    public void keepsCompliantShortNames() {        assertEquals("借条", clean("证据1 借条 2013-04-18"));
        assertEquals("银行转账回单", clean("银行转账回单（11 笔）"));
        assertEquals("账户交易明细", clean("原告账户交易明细"));
        assertEquals("证人证言", clean("证人证言（三份）"));
        // 保留型括注（非数量/载体）与组合名原样保留
        assertEquals("催收记录（短信、微信、通话）", clean("催收记录（短信、微信、通话）"));
        assertEquals("本息结算对账单及换据确认书", clean("本息结算对账单及换据确认书"));
    }

    /**
     * 清单序号被 OCR 并进名称列（holdout 实测）：序号须剥掉、书名号须去掉，
     * 否则「1《借条》」会被当成文种。
     *
     * <p>中文序号（「二营业执照」「二、借条」）不在这里兜底——那属于清单解析层的职责：
     * AIMP 解析时按「名称块左边界 + seq 值」剥掉并回填 seq（见 evidence_list._strip_name_seq），
     * 下游拿到的 name_raw 已不含序号。这里只保留无结构信息时的通用模式。</p>
     */
    @Test
    public void stripsSequenceNumberAndBookTitleBrackets() {
        assertEquals("借条", clean("1《借条》"));
        assertEquals("律师函及邮寄凭证", clean("9《律师函》及邮寄凭证"));
        // 「一审判决书」的「一」是正文，不是序号，不得剥
        assertEquals("一审判决书", clean("一审判决书"));
    }

    /** 只剩符号/数字/单字的 OCR 残片不是文种，清洗结果须为空，由调用方用页级标题兜底。 */
    @Test
    public void dropsJunkOnlyNames() {
        assertEquals("", clean("*×"));
        assertEquals("", clean("5"));
        assertEquals("", clean("——"));
        assertEquals("", clean("  "));
    }

    /** 件标题层面的纯符号残片同样要判残片，才能由页级 doc_type 补题名（FJ01 实测「*×」）。 */
    @Test
    public void symbolOnlyTitlesAreFragments() {
        assertTrue(BatchExtractionManager.isFragmentTitle("*×"));
        assertTrue(BatchExtractionManager.isFragmentTitle("◎※◎"));
        assertFalse(BatchExtractionManager.isFragmentTitle("证据目录"));
        assertFalse(BatchExtractionManager.isFragmentTitle("2024年"));
    }

}
