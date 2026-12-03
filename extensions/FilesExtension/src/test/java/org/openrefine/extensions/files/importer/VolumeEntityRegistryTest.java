package org.openrefine.extensions.files.importer;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * 卷级实体注册表（EntityObservation → CanonicalEntity）单测。
 *
 * <p>覆盖统一容错、互斥（同件共现）、多数票三条判据。</p>
 */
public class VolumeEntityRegistryTest {

    private static Map<String, Integer> counts(Object... pairs) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], (Integer) pairs[i + 1]);
        }
        return map;
    }

    private static Map<String, Set<Integer>> occurrences(Object... pairs) {
        Map<String, Set<Integer>> map = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            @SuppressWarnings("unchecked")
            List<Integer> marks = (List<Integer>) pairs[i + 1];
            map.put((String) pairs[i], new HashSet<>(marks));
        }
        return map;
    }

    @Test
    public void mergesOneCharOcrVariantWithMajority() {
        String bad = "福建间建第五建筑工程有限公司";
        String good = "福建闽建第五建筑工程有限公司";
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts(bad, 3, good, 1),
                occurrences(bad, Arrays.asList(1, 2, 3), good, Arrays.asList(16)));

        Assert.assertEquals(registry.canonicalOf(good), bad);
        Assert.assertEquals(registry.canonicalOf(bad), bad);
        Assert.assertEquals(registry.entities().size(), 1);
        Assert.assertEquals(registry.entities().get(0).aliases, Arrays.asList(good));
    }

    @Test
    public void doesNotMergeWhenNamesCoOccur() {
        String a = "袁凤仙";
        String b = "袁凤鸣";
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts(a, 2, b, 1),
                occurrences(a, Arrays.asList(1, 2), b, Arrays.asList(1)));

        Assert.assertEquals(registry.canonicalOf(b), b);
        Assert.assertTrue(registry.entities().isEmpty());
    }

    @Test
    public void doesNotMergeOnEqualVotes() {
        String a = "张三丰";
        String b = "张山峰";
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts(a, 2, b, 2),
                occurrences(a, Arrays.asList(1, 2), b, Arrays.asList(3, 4)));

        Assert.assertEquals(registry.canonicalOf(b), b);
        Assert.assertTrue(registry.entities().isEmpty());
    }

    @Test
    public void tiePrefersAuthoritativeSource() {
        String cover = "福建间建第五建筑工程有限公司";
        String license = "福建闽建第五建筑工程有限公司";
        Set<String> authoritative = new HashSet<>();
        authoritative.add(license);
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts(cover, 4, license, 4),
                occurrences(cover, Arrays.asList(1, 2, 3, 4), license, Arrays.asList(16, 17, 18, 19)),
                authoritative);

        Assert.assertEquals(registry.canonicalOf(cover), license);
        Assert.assertEquals(registry.entities().get(0).aliases, Arrays.asList(cover));
    }

    /**
     * FJ01-2026-M1-0641 实况：卷级当事人列（OCR）把「闽建」写成「间建」，且错字在更多件上出现、
     * 与正确写法在多个件里共现；正确写法来自营业执照责任者（印面登记名）。权威来源优先于
     * 多数票与「同件共现」判据——印面名称才是登记名，同件出现多为一页内不同位置的识别差异。
     */
    @Test
    public void authoritativeSourceAbsorbsOcrVariantDespiteMajorityAndCoOccurrence() {
        String cover = "福建间建第五建筑工程有限公司";
        String license = "福建闽建第五建筑工程有限公司";
        Set<String> authoritative = new HashSet<>();
        authoritative.add(license);
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts(cover, 56, license, 36),
                occurrences(cover, Arrays.asList(2, 3, 4, 10, 11, 12),
                        license, Arrays.asList(10, 11, 16)),
                authoritative);

        Assert.assertEquals(registry.canonicalOf(cover), license);
        Assert.assertEquals(registry.canonicalOf(license), license);
        Assert.assertEquals(registry.entities().size(), 1);
        Assert.assertEquals(registry.entities().get(0).aliases, Arrays.asList(cover));
    }

    @Test
    public void doesNotMergeShortNames() {
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts("张三", 3, "张四", 1),
                occurrences("张三", Arrays.asList(1, 2, 3), "张四", Arrays.asList(4)));

        Assert.assertEquals(registry.canonicalOf("张四"), "张四");
        Assert.assertTrue(registry.entities().isEmpty());
    }

    @Test
    public void differentLengthsAllowOnlyOneEdit() {
        String shortName = "苏州某某有限公司";
        String longName = "苏州某某有限责任公司";
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts(shortName, 3, longName, 1),
                occurrences(shortName, Arrays.asList(1, 2, 3), longName, Arrays.asList(4)));

        // 长度差 2 > 允许的 1（长度不同不放宽到 2），不并
        Assert.assertEquals(registry.canonicalOf(longName), longName);
        Assert.assertTrue(registry.entities().isEmpty());
    }

    /**
     * 页级责任者同样会有 OCR 错字页（FJ01 页级责任者既有「闽建」也有「间建」）。此时两个写法
     * 都进了权威集合，若不做冲突消解，权威吸收会因「两边都权威」而整组跳过，等于没归并。
     * 规则：互为近邻的权威写法里取计数最高者为锚，其余降级后被吸收。
     */
    @Test
    public void authoritativeConflictKeepsFrequentSpellingAsAnchor() {
        String bad = "福建间建第五建筑工程有限公司";
        String good = "福建闽建第五建筑工程有限公司";
        Set<String> authoritative = new HashSet<>(Arrays.asList(bad, good));
        VolumeEntityRegistry registry = VolumeEntityRegistry.build(
                counts(bad, 3, good, 27),
                occurrences(bad, Arrays.asList(2), good, Arrays.asList(10, 19)),
                authoritative);

        Assert.assertEquals(registry.canonicalOf(bad), good);
        Assert.assertEquals(registry.canonicalOf(good), good);
        Assert.assertEquals(registry.entities().size(), 1);
        Assert.assertEquals(registry.entities().get(0).aliases, Arrays.asList(bad));
    }

    @Test
    public void toleranceRules() {
        Assert.assertTrue(VolumeEntityRegistry.withinTolerance(
                "福建间建第五建筑工程有限公司", "福建闽建第五建筑工程有限公司"));
        Assert.assertTrue(VolumeEntityRegistry.withinTolerance("袁凤仙", "袁风仙"));
        Assert.assertFalse(VolumeEntityRegistry.withinTolerance("张三", "张四"));   // 2 字不放宽
        Assert.assertFalse(VolumeEntityRegistry.withinTolerance(
                "苏州某某有限公司", "苏州某某有限责任公司"));
    }
}
