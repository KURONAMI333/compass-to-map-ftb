package com.kuronami.compasstomapftb;

import com.kuronami.compasstomapftb.client.SeenKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SeenKeys} の重複判定・LRU 上限を検査する。Minecraft のクラスには触れない。
 */
class SeenKeysTest {

    @AfterEach
    void cleanup() {
        SeenKeys.clear();
    }

    @Test
    void firstSeenReturnsTrue() {
        assertTrue(SeenKeys.add("overworld|STRUCTURE|minecraft:village_plains|100|200"));
    }

    @Test
    void secondSeenReturnsFalse() {
        String key = "overworld|BIOME|minecraft:desert|10|20";
        assertTrue(SeenKeys.add(key));
        assertFalse(SeenKeys.add(key));
    }

    @Test
    void afterClearSameKeyIsFreshAgain() {
        String key = "overworld|STRUCTURE|minecraft:stronghold|0|0";
        assertTrue(SeenKeys.add(key));
        SeenKeys.clear();
        assertTrue(SeenKeys.add(key));
    }

    @Test
    void oldestEntryDroppedWhenOverCapacity() {
        // 上限は512件。513件目を入れると1件目（最古）が捨てられ、再登録できるようになる。
        for (int i = 0; i < 512; i++) {
            assertTrue(SeenKeys.add("key-" + i));
        }
        // 513件目を追加 → 最古の "key-0" が捨てられる。
        assertTrue(SeenKeys.add("key-512"));

        // 最古の key-0 はもう記憶されていないので、再度 add すると true（＝初回扱い）に戻る。
        // （この再 add 自体が514件目の挿入になり key-1 を新たに最古として捨てるので、
        //  この後で key-1 を検査してはいけない — 検査は別テストに分ける）
        assertTrue(SeenKeys.add("key-0"));
    }

    @Test
    void recentEntrySurvivesSingleEviction() {
        // 上限を1件超えても、直近に追加した key はまだ残っている（捨てられるのは常に最古の1件だけ）。
        for (int i = 0; i < 512; i++) {
            SeenKeys.add("key-" + i);
        }
        SeenKeys.add("key-512"); // 最古の key-0 だけが捨てられる。

        assertFalse(SeenKeys.add("key-511"));
    }

    @Test
    void infoOwnerRejectsStaleInfoAfterTargetChangeAndResetsOnClear() {
        assertTrue(SeenKeys.acceptStructureInfo(100, -200, "minecraft:overworld", "minecraft:village_plains"));
        assertTrue(SeenKeys.acceptStructureInfo(100, -200, "minecraft:overworld", "minecraft:village_plains"));

        // target を変えても旧 STRUCTURE_INFO が残るケース: 別の structureId での登録を弾く
        assertFalse(SeenKeys.acceptStructureInfo(100, -200, "minecraft:overworld", "minecraft:stronghold"));

        // 次元または座標が違えば新規として受け入れる
        assertTrue(SeenKeys.acceptStructureInfo(100, -200, "minecraft:the_nether", "minecraft:stronghold"));
        assertTrue(SeenKeys.acceptStructureInfo(500, 800, "minecraft:overworld", "minecraft:stronghold"));

        // ログアウト / ワールド切替時の clear() でリセットされる
        SeenKeys.clear();
        assertTrue(SeenKeys.acceptStructureInfo(100, -200, "minecraft:overworld", "minecraft:stronghold"));
    }

    @Test
    void structureCompassRequiresCooldownAndBlocksStaleEvenWhenSecondCompassTriggersCooldown() {
        // priming 中・クールダウン無しで観測した古い位置 (100, -200) は未検証 sentinel として記録される
        assertFalse(SeenKeys.shouldRegisterStructureCompass(
                "minecraft:overworld", "minecraft:stronghold", 100, -200, true, false));
        assertFalse(SeenKeys.shouldRegisterStructureCompass(
                "minecraft:overworld", "minecraft:stronghold", 100, -200, false, false));
        // 2本目のコンパス検索で共有クールダウン (onCooldown=true) が立っても、古い位置は偽ピンにさせない
        assertFalse(SeenKeys.shouldRegisterStructureCompass(
                "minecraft:overworld", "minecraft:stronghold", 100, -200, false, true));

        // 実際に新規検索成功（未観測の新位置 + onCooldown=true）した本物のターゲットは登録される
        assertTrue(SeenKeys.shouldRegisterStructureCompass(
                "minecraft:overworld", "minecraft:village_plains", 300, -400, false, true));
        // 同一セッション重複は弾かれる
        assertFalse(SeenKeys.shouldRegisterStructureCompass(
                "minecraft:overworld", "minecraft:village_plains", 300, -400, false, true));
        // クールダウン中に target だけ書き換えても旧座標で偽ピンは立たない
        assertFalse(SeenKeys.shouldRegisterStructureCompass(
                "minecraft:overworld", "minecraft:stronghold", 300, -400, false, true));
        // 別次元なら同一 X/Z でも新規発見として登録される
        assertTrue(SeenKeys.shouldRegisterStructureCompass(
                "minecraft:the_nether", "minecraft:ruined_portal", 300, -400, false, true));
        // クールダウン無しログの間引きは同一位置につき 1 回だけ true
        assertTrue(SeenKeys.shouldLogNoCooldown("minecraft:overworld", 100, -200));
        assertFalse(SeenKeys.shouldLogNoCooldown("minecraft:overworld", 100, -200));
    }

    @Test
    void infoOwnerIsBoundedAtMaxSize() {
        for (int i = 0; i < 512; i++) {
            assertTrue(SeenKeys.acceptStructureInfo(i, 0, "minecraft:overworld", "minecraft:village_plains"));
        }
        // 513件目で最古 (0, 0) が押し出される
        assertTrue(SeenKeys.acceptStructureInfo(512, 0, "minecraft:overworld", "minecraft:village_plains"));
        assertTrue(SeenKeys.acceptStructureInfo(0, 0, "minecraft:overworld", "minecraft:stronghold"));
    }
}
