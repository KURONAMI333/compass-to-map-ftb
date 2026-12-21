package com.kuronami.compasstomapftb.client;

import java.util.Iterator;
import java.util.LinkedHashMap;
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
     * 偽 waypoint を防ぐ。key: {@code "dimensionId|x|z"}、value: クールダウン中に最初に見た対象 ID。
     * Structure Compass の保存 Y は常に 0 のため key に含めない。上限は {@link #MAX_SIZE} 件。
     */
    private static final Map<String, String> INFO_OWNER = new LinkedHashMap<>();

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
     * Structure Compass の {@code STRUCTURE_INFO}（次元＋X/Z）に対して最初に見た対象 ID を記録し、
     * 同じ位置に対して別の対象 ID が来た場合（クールダウン中の target 変更）は
     * {@code false} を返して偽 waypoint 登録を弾く。
     */
    public static synchronized boolean acceptStructureInfo(int x, int z, String dimensionId, String structureId) {
        String posKey = dimensionId + "|" + x + "|" + z;
        String owner = INFO_OWNER.get(posKey);
        if (owner == null) {
            INFO_OWNER.put(posKey, structureId);
            if (INFO_OWNER.size() > MAX_SIZE) {
                Iterator<String> it = INFO_OWNER.keySet().iterator();
                it.next();
                it.remove();
            }
            return true;
        }
        return owner.equals(structureId);
    }

    /**
     * Structure Compass の発見を今すぐ登録してよいかを一括判定する純関数。
     *
     * <p>Structure Compass は検索成功時のみアイテムクールダウン（100 tick）を付与し、
     * target 変更・検索失敗・ログイン持ち越しではクールダウンが付かない。
     * {@code priming || !onCooldown} の場合は {@code INFO_OWNER} も {@code SEEN} も汚さずに弾く。
     */
    public static synchronized boolean shouldRegisterStructureCompass(
            String dimensionId, String structureId, int x, int z, boolean priming, boolean onCooldown) {
        if (priming || !onCooldown) return false;
        if (!acceptStructureInfo(x, z, dimensionId, structureId)) return false;
        return add(keyOf("STRUCTURE_COMPASS", dimensionId, structureId, x, z));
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
