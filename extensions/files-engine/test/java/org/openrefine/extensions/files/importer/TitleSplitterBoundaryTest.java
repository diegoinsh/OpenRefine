package org.openrefine.extensions.files.importer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.testng.annotations.Test;

/**
 * 定件边界的两个回归点（2026-12-02 用户反馈）：
 * 1) OCR 把页首读成纯符号（「*×」「￥*」）不能当件名，应并入前件并交给页级文种补名；
 * 2) 「附：…」「附件N」是所属文书的附件，不另起一件（调解协议 0071-0072 实测）。
 */
public class TitleSplitterBoundaryTest {

    @Test
    public void symbolOnlyTitlesAreNoise() {
        assertTrue(TitleSplitter.isNoiseTitle("*×"));
        assertTrue(TitleSplitter.isNoiseTitle("￥*"));
        assertTrue(TitleSplitter.isNoiseTitle("项目"));
        assertTrue(TitleSplitter.isNoiseTitle("合计"));
        assertFalse(TitleSplitter.isNoiseTitle("营业执照"));
        assertFalse(TitleSplitter.isNoiseTitle("国家企业信用信息公示系统"));
    }

    @Test
    public void attachmentHeadingsAreRecognized() {
        assertTrue(TitleSplitter.isAttachmentHeading("附：财产交割与履行确认"));
        assertTrue(TitleSplitter.isAttachmentHeading("附件1 财产清单"));
        assertTrue(TitleSplitter.isAttachmentHeading("附表 二"));
        assertFalse(TitleSplitter.isAttachmentHeading("财产交割与履行确认"));
        assertFalse(TitleSplitter.isAttachmentHeading("调解协议"));
    }

    @Test
    public void attachmentPageMergesIntoPreviousPiece() {
        List<String> titles = Arrays.asList("调解协议", "调解协议", "附：财产交割与履行确认");
        List<TitleSplitter.Piece> pieces = TitleSplitter.splitByMaterial(titles, null, null);
        assertEquals(pieces.size(), 1);
        assertEquals(pieces.get(0).startPage, 1);
        assertEquals(pieces.get(0).endPage, 3);
        assertEquals(pieces.get(0).title, "调解协议");
    }

    @Test
    public void tableHeaderTitleDoesNotStartNewPiece() {
        List<String> titles = Arrays.asList("调解协议", "调解协议", "项目");
        List<TitleSplitter.Piece> pieces = TitleSplitter.splitByMaterial(titles, null, null);
        assertEquals(pieces.size(), 1);
        assertEquals(pieces.get(0).endPage, 3);
    }

    @Test
    public void symbolPageMergesIntoPreviousPiece() {
        List<String> titles = Arrays.asList("营业执照", "￥*");
        List<TitleSplitter.Piece> pieces = TitleSplitter.splitByMaterial(titles, null, null);
        assertEquals(pieces.size(), 1);
        assertEquals(pieces.get(0).endPage, 2);
    }
}
