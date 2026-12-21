package com.kuronami.compasstomapftb.client;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * セッション内の重複登録防止。{@link Discovery#key()} を記録するだけの純 Java クラスで、
 * Minecraft のクラスには一切触れない（JUnit で直接テストするため）。
 *
 * <p>C2M（mod-003）の {@code CompassWatcher#recordSeen} と同じ LRU 形（{@link LinkedHashSet}
 * + 上限超過で最古を1件捨てる）だが、C2M はプレイヤーごとに {@code Map<UUID, Set<String>>} を
 * 持つのに対し、こちらはクライアント側でログインプレイヤーが常に1人なので単一 {@link Set} でよい。
 */
public final class SeenKeys {

    private static final int MAX_SIZE = 512;

    private static final Set<String> SEEN = new LinkedHashSet<>();

    /**
     * Structure Compass の target 変更時に旧 {@code STRUCTURE_INFO} が残ることで起きる
     * 偽 waypoint を防ぐ。key: {@code "x|y|z|dimensionId"}、value: 最初にその座標で見た対象 ID。
     */
    private static final Map<String, String> INFO_OWNER = new HashMap<>();

    private SeenKeys() {}

    /**
     * 重複判定の key を組み立てる。**種別で座標の扱いが違う**（理由は {@link Discovery#key()}）。
     *
     * <p>{@link Discovery} は {@code ResourceKey<Level>} を持つため JUnit から組み立てられない。
     * 規則そのものはここに置いて Minecraft のクラスに触れない形にし、{@link Discovery#key()} は
     * これを呼ぶだけにする。**テストはこのメソッドを直接叩く**（規則を変えたらテストが落ちる）。
     *
     * @param kind {@link Discovery.Kind} の名前（{@code "STRUCTURE"} / {@code "BIOME"}）
     */
    public static String keyOf(String kind, String id, int x, int z) {
        String base = kind + "|" + id;
        return "STRUCTURE".equals(kind) ? base + "|" + x + "|" + z : base;
    }

    /**
     * 次元込みの重複判定 key（Structure Compass 用）。
     * Structure Compass は発見時の次元を保持するため、次元・構造物 ID・x・z をすべて含める。
     */
    public static String keyOf(String kind, String dimensionId, String id, int x, int z) {
        return kind + "|" + dimensionId + "|" + id + "|" + x + "|" + z;
    }

    /**
     * Structure Compass の {@code STRUCTURE_INFO}（座標＋次元）に対して、最初に見た対象 ID を記録し、
     * 同じ情報に対して別の対象 ID が来た場合（target 変更時に旧 {@code STRUCTURE_INFO} が残った場合）は
     * {@code false} を返して偽 waypoint 登録を弾く。
     */
    public static synchronized boolean acceptStructureInfo(int x, int y, int z, String dimensionId, String structureId) {
        String posKey = x + "|" + y + "|" + z + "|" + dimensionId;
        String owner = INFO_OWNER.computeIfAbsent(posKey, k -> structureId);
        return owner.equals(structureId);
    }

    /**
     * 初めて見た key なら記録して {@code true} を返す。既に見ていれば {@code false}。
     * 上限 {@value #MAX_SIZE} 件を超えたら、挿入順で最も古いものを1件捨てる。
     */
    public static synchronized boolean add(String key) {
        if (!SEEN.add(key)) return false;
        if (SEEN.size() > MAX_SIZE) {
            Iterator<String> it = SEEN.iterator();
            it.next();
            it.remove();
        }
        return true;
    }

    /**
     * 記録を取り消す。登録に失敗して発見を捨てた時に呼ぶ。
     *
     * <p>これが無いと、保留キューのタイムアウトで捨てられた発見の key が残り続け、
     * コンパスが FOUND のまま手元にあってもそのセッション中は二度と登録されない
     * （症状が「何も起きない」なので、利用者からは原因の分からない不具合に見える）。
     */
    public static synchronized void remove(String key) {
        SEEN.remove(key);
    }

    /** ログアウト・ワールド切替時に全部忘れる。 */
    public static synchronized void clear() {
        SEEN.clear();
        INFO_OWNER.clear();
    }
}
