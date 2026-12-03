package org.openrefine.extensions.files.importer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 卷级实体注册表：EntityObservation → CanonicalEntity（party-role-extraction-design 第九节，
 * 2026-12-02 提案的落地实现）。
 *
 * <p>同一主体在卷内常有多种写法：封面角色栏、文书首部、证照/执照责任者、手写材料错字
 * （实测 FJ01-2026-M1-0641：封面「福建间建…」，营业执照「福建闽建…」）。这里把所有
 * 观察到的名字收进来，选举规范名并记录别名，供三处共用：</p>
 * <ul>
 *   <li>OR 卷级列归并（当事人/原告/被告/第三人）与角色栏交叉校验；</li>
 *   <li>AIMP 分件归桶的方别判定（通过 party_roles.entities 传入别名表）；</li>
 *   <li>RCP 无注册表通道（SSO 直连）的同规则近似匹配。</li>
 * </ul>
 *
 * <p>选举判据（与证据清单方别链同源）：</p>
 * <ol>
 *   <li><b>统一容错</b>：长度 3–7 容 1 字差；≥8 字且等长容 2 字差，长度不同容 1 字差
 *       （2 字姓名不放宽：张三／张四只差一字但常是两个人）；</li>
 *   <li><b>权威优先</b>：证照/文书印面责任者是登记名，吸收其唯一近邻——不看计数、不看共现
 *       （印面名与 OCR 错字同页出现是常态）；两个权威名之间不互相归并；</li>
 *   <li><b>互斥性</b>：非权威观察值在同一件共现 ⇒ 是两个实体（兄弟姐妹、关联公司），不并；</li>
 *   <li><b>多数票</b>：其余只把少数派并入出现次数更多的近邻；票数相同或出现两个同票近邻时不并。</li>
 * </ol>
 */
final class VolumeEntityRegistry {

    /** 规范实体：规范名 + 别名（别名不含规范名本身） + 观察次数。 */
    static final class Entity {
        final String canonical;
        final List<String> aliases;
        final int count;

        Entity(String canonical, List<String> aliases, int count) {
            this.canonical = canonical;
            this.aliases = aliases;
            this.count = count;
        }
    }

    /** 别名 → 规范名（含规范名自身）；链式追溯在 {@link #canonicalOf} 内做。 */
    private final Map<String, String> redirect = new LinkedHashMap<>();
    private final List<Entity> entities = new ArrayList<>();

    private VolumeEntityRegistry() {
    }

    /**
     * 由观察计数构建注册表。
     *
     * @param counts      每个观察值出现的次数（件数或页数）
     * @param occurrences 每个观察值出现过的件/页集合，用于「从未共现」判据
     */
    static VolumeEntityRegistry build(Map<String, Integer> counts,
                                      Map<String, ? extends Collection<Integer>> occurrences) {
        return build(counts, occurrences, java.util.Collections.emptySet());
    }

    /**
     * 同上，另带「权威观察值」集合：证照/文书印面责任者视为权威来源。
     *
     * <p>权威来源优先于多数票与「同件共现」判据：营业执照等印面名称才是登记名，卷级当事人列
     * 常把其中一个字认错（FJ01「闽建／间建」），且错字在多件上重复出现、与正确写法共现——
     * 单靠计票与互斥都纠正不了，只能以印面名称为锚吸收其唯一近邻。</p>
     */
    static VolumeEntityRegistry build(Map<String, Integer> counts,
                                      Map<String, ? extends Collection<Integer>> occurrences,
                                      Set<String> authoritative) {
        VolumeEntityRegistry registry = new VolumeEntityRegistry();
        if (counts == null || counts.isEmpty()) return registry;
        List<String> names = new ArrayList<>();
        for (String name : counts.keySet()) {
            if (name != null && !name.trim().isEmpty()) names.add(name.trim());
        }
        Set<String> authNames = new LinkedHashSet<>();
        if (authoritative != null) {
            for (String name : names) {
                if (authoritative.contains(name)) authNames.add(name);
            }
        }
        // 权威集合内的冲突消解：责任者字段本身也会 OCR 出错（FJ01 页级责任者既有
        // 「闽建」也有「间建」），若把两种写法都当权威，权威吸收会因「两边都权威」而跳过。
        // 互为近邻的多个权威写法里，只保留计数最高者作锚，其余降级为非权威后被吸收。
        if (authNames.size() > 1) {
            List<String> authList = new ArrayList<>(authNames);
            for (String weak : authList) {
                if (!authNames.contains(weak)) continue;
                int weakCount = counts.getOrDefault(weak, 0);
                for (String strong : authList) {
                    if (strong.equals(weak) || !authNames.contains(strong)) continue;
                    if (!withinTolerance(weak, strong)) continue;
                    // 计数必须严格更高：平票裁决不了就不动，避免任意选一个
                    if (counts.getOrDefault(strong, 0) <= weakCount) continue;
                    authNames.remove(weak);
                    break;
                }
            }
        }
        Map<String, String> local = new LinkedHashMap<>();
        // 第一轮：权威来源吸收非权威近邻（唯一匹配时）。不看计数、不看共现——
        // 印面名称与 OCR 错字同页出现是常态，不应因此判成两个主体。
        if (!authNames.isEmpty()) {
            Map<String, String> absorb = new LinkedHashMap<>();
            Set<String> ambiguous = new LinkedHashSet<>();
            for (String auth : authNames) {
                for (String other : names) {
                    if (other.equals(auth) || authNames.contains(other)) continue;
                    if (!withinTolerance(auth, other)) continue;
                    String prev = absorb.get(other);
                    if (prev != null && !prev.equals(auth)) {
                        ambiguous.add(other);
                    } else {
                        absorb.put(other, auth);
                    }
                }
            }
            for (Map.Entry<String, String> e : absorb.entrySet()) {
                if (!ambiguous.contains(e.getKey())) local.put(e.getKey(), e.getValue());
            }
        }
        // 第二轮：其余观察值按多数票归并（只向计数更多的名字，平票不并），权威名不向非权威名归并。
        for (String name : names) {
            if (local.containsKey(name)) continue;
            if (authNames.contains(name)) continue;
            String matched = null;
            int matchedCount = 0;
            boolean ambiguous = false;
            int ownCount = counts.getOrDefault(name, 0);
            for (String other : names) {
                if (other.equals(name)) continue;
                if (!withinTolerance(name, other)) continue;
                if (coOccurs(occurrences, name, other)) continue;
                int otherCount = counts.getOrDefault(other, 0);
                // 只向出现次数更多的名字归并：天然避免双向成环。
                if (otherCount <= ownCount) continue;
                if (otherCount > matchedCount) {
                    matched = other;
                    matchedCount = otherCount;
                    ambiguous = false;
                } else if (otherCount == matchedCount) {
                    ambiguous = true;
                }
            }
            if (matched != null && !ambiguous) local.put(name, matched);
        }
        if (local.isEmpty()) return registry;
        // 压平链式重定向（A→B→C 取 C），并防环
        for (String name : names) {
            String target = name;
            Set<String> guard = new LinkedHashSet<>();
            while (local.containsKey(target) && guard.add(target)) {
                target = local.get(target);
            }
            if (!target.equals(name)) registry.redirect.put(name, target);
        }
        Map<String, List<String>> aliases = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : registry.redirect.entrySet()) {
            aliases.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
        }
        for (Map.Entry<String, List<String>> e : aliases.entrySet()) {
            registry.entities.add(new Entity(e.getKey(), e.getValue(),
                    counts.getOrDefault(e.getKey(), 0)));
        }
        return registry;
    }

    /** 观察值对应的规范名；未发生归并时返回自身。 */
    String canonicalOf(String name) {
        if (name == null) return null;
        String key = name.trim();
        if (key.isEmpty()) return key;
        return redirect.getOrDefault(key, key);
    }

    /** 把一组名字映射为规范名并去重（保序）。 */
    List<String> canonicalList(Collection<String> names) {
        List<String> out = new ArrayList<>();
        if (names == null) return out;
        for (String name : names) {
            String c = canonicalOf(name);
            if (c != null && !c.isEmpty() && !out.contains(c)) out.add(c);
        }
        return out;
    }

    /** 发生过归并的实体（别名至少 2 个写法）；供下发给下游做别名匹配。 */
    List<Entity> entities() {
        return entities;
    }

    boolean hasAliases() {
        return !entities.isEmpty();
    }

    /**
     * 统一容错判据：3–7 字容 1 字差；≥8 字等长容 2、长度不同容 1。
     *
     * <p>等长才放宽到 2，避免把「…有限公司」与「…有限责任公司」以外的
     * 长短差异（如公司与其工会）误并。</p>
     */
    static boolean withinTolerance(String a, String b) {
        if (a == null || b == null) return false;
        String x = a.trim();
        String y = b.trim();
        if (x.isEmpty() || y.isEmpty() || x.equals(y)) return false;
        int shorter = Math.min(x.length(), y.length());
        int allowed;
        if (shorter >= 8) {
            allowed = x.length() == y.length() ? 2 : 1;
        } else if (shorter >= 3) {
            // 3 字姓名（袁凤仙／袁风仙）沿用旧当事人列口径容 1；
            // 2 字姓名不放宽（张三／张四 只差一字但常是两个人）
            allowed = 1;
        } else {
            return false;
        }
        if (Math.abs(x.length() - y.length()) > allowed) return false;
        return editDistance(x, y) <= allowed;
    }

    private static boolean coOccurs(Map<String, ? extends Collection<Integer>> occurrences,
                                    String a, String b) {
        if (occurrences == null) return false;
        Collection<Integer> pa = occurrences.get(a);
        Collection<Integer> pb = occurrences.get(b);
        if (pa == null || pb == null || pa.isEmpty() || pb.isEmpty()) return false;
        Collection<Integer> small = pa.size() <= pb.size() ? pa : pb;
        Collection<Integer> big = small == pa ? pb : pa;
        for (Integer mark : small) {
            if (big.contains(mark)) return true;
        }
        return false;
    }

    /** 逐字符 Levenshtein 距离（名字都很短，直接算即可）。 */
    static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            prev = cur;
        }
        return prev[b.length()];
    }
}
