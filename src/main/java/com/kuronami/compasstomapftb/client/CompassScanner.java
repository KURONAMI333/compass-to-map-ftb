package com.kuronami.compasstomapftb.client;

import com.kuronami.compasstomapftb.CompassToMapFtb;
import com.kuronami.compasstomapftb.Config;
import com.kuronami.compasstomapftb.compat.ftb.FtbWaypointSink;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * コンパスの検出層。クライアント tick からインベントリ（防具・オフハンド込み）を走査し、
 * Nature's Compass / Explorer's Compass が FOUND を返していれば {@link Discovery} を作って
 * 登録層（{@link FtbWaypointSink}）へ渡す。
 *
 * <p>EC / NC はどちらも optional 依存。API 不一致・クラス不在で本体クラスのロード自体が
 * 巻き込まれないよう、各 MOD への参照は {@link ECInner} / {@link NCInner} に閉じ込める
 * （C2M（mod-003）の {@code CompassWatcher} の ECInner / NCInner と同じ形）。
 * クライアント側でこの component が実際に読めることは、専用サーバー越しの実測で確認済み
 * （2026-09-06。サーバーが書いた値をクライアントが別プロセスから読めた）。
 */
@EventBusSubscriber(modid = CompassToMapFtb.MODID, value = Dist.CLIENT)
public final class CompassScanner {

    /**
     * インベントリ走査の間隔（tick）。**毎 tick 走査する。**
     *
     * <p>単に FOUND を拾うだけなら 10 tick で足りる。毎 tick にしているのは
     * {@link #STALE_AT_LOGIN} の解除に「コンパスが FOUND から外れた瞬間」を捉える必要があるため。
     * 間隔を空けると、足元のバイオームを検索した時のように一瞬で終わる検索で
     * SEARCHING を見逃し、再検索が登録されないまま残る。走査は空スロットの読み飛ばしが
     * ほとんどなので毎 tick でも軽い。
     */
    private static final int SCAN_INTERVAL_TICKS = 1;

    /** ログイン直後に「登録しない」窓の長さ（tick）。1.5 秒。 */
    private static final int PRIMING_TICKS = 30;

    /** {@link FtbWaypointSink#tick()} を呼ぶ間隔（tick）。 */
    private static final int SINK_TICK_INTERVAL_TICKS = 20;

    private static int tick = 0;

    /**
     * ログイン直後、既に FOUND のコンパスを「発見済み」として記録するだけで登録しない走査の残り回数。
     *
     * <p>コンパスは検索結果を持ち越すので、ログイン時点で FOUND なのは<b>前のセッションの結果</b>で
     * あって新しい発見ではない。そのまま登録すると、別の次元でログインした時にそこへ他次元の座標が立つ。
     * インベントリの同期はログイン直後に届くが1 tick 精度で保証されないので、数回ぶんの余裕を取る。
     * この窓（30 tick ＝ 1.5 秒）の間に実際の検索が完了することはない（GUI を開いて対象を選ぶ操作が要る）。
     */
    private static int primingTicksLeft = 0;

    /**
     * ログイン時点で既に FOUND だった発見の key。**登録しないが、{@code SeenKeys} には入れない。**
     *
     * <p>`SeenKeys` に入れてしまうと、そのセッション中ずっとその対象を登録できなくなる。
     * 実害: 利用者がピンを削除して入り直し、同じ対象を再検索しても**何も起きない**。前セッションで config を off に
     * していて今セッションで on にした場合も同じく永久に登録されない。
     *
     * <p>代わりにここへ入れ、**そのコンパスが FOUND から外れた時点で解除する**。
     * 再検索は必ず SEARCHING を通るので、実際に検索し直せば次の FOUND は登録される。
     */
    private static final Set<String> STALE_AT_LOGIN = new HashSet<>();

    /** 今回の走査で FOUND だった key（{@link #STALE_AT_LOGIN} の解除判定に使う）。 */
    private static final Set<String> FOUND_THIS_SCAN = new HashSet<>();

    /**
     * EC / NC が導入されているか。**未導入を例外で検出しない**ための門番。
     *
     * <p>Inner class の隔離だけでも落ちはしないが、それだと「EC を入れていないだけ」の
     * 正規の構成（片方だけ導入）でも NoClassDefFoundError の warn が log に出てしまう。
     * C2M（mod-003）の {@code CompassWatcher:74,86} と同じく先に {@link ModList} で弾く。
     * Inner class の catch は残す（導入されているが API が変わった場合の受け皿）。
     *
     * <p><b>static final で持たない。</b> {@code @EventBusSubscriber} のクラスがいつロードされるかは
     * 同居する MOD の顔ぶれで変わり、{@link ModList} が揃う前にロードされると false のまま固まる。
     * 実際に JourneyMap を同居させた構成で検出が丸ごと止まった（2026-09-06 実測）。
     * 最初の走査（＝ワールドに入った後）で1回だけ解決する。
     */
    private static Boolean ecLoaded;
    private static Boolean ncLoaded;
    private static Boolean scLoaded;
    private static volatile boolean scApiBroken = false;

    /** {@link #compassModsResolved()} が失敗した回数。既定値のまま黙り込まないための計数。 */
    private static int resolveFailures = 0;

    private static boolean compassModsResolved() {
        // 一部だけ代入された状態を「解決済み」と誤判定すると、次の走査で unboxing の NPE になる。
        if (ecLoaded != null && ncLoaded != null && scLoaded != null) return true;
        try {
            boolean ec = ModList.get().isLoaded("explorerscompass");
            boolean nc = ModList.get().isLoaded("naturescompass");
            boolean sc = ModList.get().isLoaded("structurecompass");
            ecLoaded = ec;
            ncLoaded = nc;
            scLoaded = sc;
        } catch (Throwable t) {
            // 無言で諦めない。ここが黙ると「何も起きない」症状になり、原因に辿り着けなくなる。
            if (++resolveFailures == 100) {
                CompassToMapFtb.LOGGER.warn(
                        "Could not determine whether Explorer's/Nature's/Structure Compass are installed"
                                + " after {} tries; compass detection is not running: {}",
                        resolveFailures, t.toString());
            }
            return false;
        }
        CompassToMapFtb.LOGGER.info(
                "Compass detection ready: Explorer's Compass={} / Nature's Compass={} / Structure Compass={}",
                ecLoaded, ncLoaded, scLoaded);
        return true;
    }

    private CompassScanner() {}

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        tick++;

        Minecraft mc = Minecraft.getInstance();
        // タイトル画面では保留キューも回さない（ワールドに居ないので manager は取れず、
        // 空振りのリトライで保留が寿命を削られるだけになる）。
        if (mc.player == null) return;

        // 保留キューの再試行（ログイン直後の MapManager 初期化待ちを拾う）。
        if (tick % SINK_TICK_INTERVAL_TICKS == 0) {
            FtbWaypointSink.tick();
        }

        if (tick % SCAN_INTERVAL_TICKS != 0) return;

        Level level = mc.player.level();
        ResourceKey<Level> dimension = level.dimension();

        // getContainerSize() は items(36) + armor(4) + offhand(1) = 41 を返す
        // （1.21.1 の net.minecraft.world.entity.player.Inventory を javap で実測確認済み）。
        // C2M（mod-003）のように offhand だけ別扱いで読む必要はなく、この1ループで
        // メインインベントリ・防具・オフハンドの全スロットを漏れなく走査できる。
        if (!compassModsResolved()) return;

        boolean priming = primingTicksLeft > 0;
        if (priming) primingTicksLeft--;

        FOUND_THIS_SCAN.clear();

        Inventory inv = mc.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            scanStack(inv.getItem(i), mc, level, dimension, priming);
        }
        // カーソル保持中のコンパスが1走査だけ消えて STALE_AT_LOGIN が誤解除されるのを防ぐ。
        if (mc.player.containerMenu != null) {
            scanStack(mc.player.containerMenu.getCarried(), mc, level, dimension, priming);
        }

        // 手元から FOUND が消えた key は「前セッションの持ち越し」ではなくなる。
        // 再検索は SEARCHING を通るので、ここで解除されて次の FOUND が登録される。
        if (!STALE_AT_LOGIN.isEmpty()) STALE_AT_LOGIN.retainAll(FOUND_THIS_SCAN);
    }

    private static void scanStack(ItemStack stack, Minecraft mc, Level level,
                                  ResourceKey<Level> dimension, boolean priming) {
        if (stack.isEmpty()) return;

        // C2M は最初の1本で打ち切るが、本作は複数同時 FOUND を取りこぼさないため
        // break せずに全スロットを見続ける。
        if (ecLoaded) ECInner.tryHandle(stack, level, dimension, priming);
        if (ncLoaded) NCInner.tryHandle(stack, level, dimension, priming);
        if (scLoaded && !scApiBroken) {
            ScReading reading;
            try {
                reading = SCInner.readFound(stack);
            } catch (LinkageError | RuntimeException t) {
                scApiBroken = true;
                CompassToMapFtb.LOGGER.warn(
                        "Structure Compass API mismatch or class missing. Structure Compass detection disabled until restart: {}",
                        t.toString());
                return;
            }
            if (reading != null) {
                try {
                    boolean onCooldown = mc.player.getCooldowns().isOnCooldown(stack.getItem());
                    handleStructureCompassFound(reading, level, priming, onCooldown);
                } catch (RuntimeException t) {
                    CompassToMapFtb.LOGGER.warn("Structure Compass waypoint handling failed: {}", t.toString());
                }
            }
        }
    }

    @SubscribeEvent
    public static void onLoggingIn(ClientPlayerNetworkEvent.LoggingIn event) {
        SeenKeys.clear();
        STALE_AT_LOGIN.clear();
        FtbWaypointSink.clearPending();
        primingTicksLeft = PRIMING_TICKS;
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        SeenKeys.clear();
        STALE_AT_LOGIN.clear();
        FtbWaypointSink.clearPending();
    }

    /**
     * 共通の登録判定（EC / NC）: config → 重複判定（SeenKeys）→ Y 推定 → 登録層へ渡す、の順。
     * config が off の kind は SeenKeys にも記録しない（後で config を on にした時に効くように）。
     */
    private static void handleFound(Discovery.Kind kind, String id, Integer x, Integer z,
                                    ResourceKey<Level> dimension, Level level, boolean priming) {
        if (id == null || id.isEmpty() || x == null || z == null || dimension == null) return;

        boolean enabled = switch (kind) {
            case STRUCTURE, STRUCTURE_COMPASS -> Config.STRUCTURES.get();
            case BIOME -> Config.BIOMES.get();
        };
        if (!enabled) return;

        Discovery d = new Discovery(kind, id, x, z, dimension);
        String key = d.key();
        FOUND_THIS_SCAN.add(key);

        // ログイン時点で既に FOUND だったものは前のセッションの結果。登録しない。
        // SeenKeys には入れない（入れるとセッション中ずっと登録できなくなる）。
        if (priming) {
            STALE_AT_LOGIN.add(key);
            return;
        }
        if (STALE_AT_LOGIN.contains(key)) return;

        if (!SeenKeys.add(key)) return;

        int y = dimension.equals(level.dimension())
                ? YEstimator.estimate(level, x, z, id, kind == Discovery.Kind.BIOME)
                : YEstimator.fallback(dimension.location().toString(), id, kind == Discovery.Kind.BIOME);
        FtbWaypointSink.offer(d, y);
    }

    /**
     * Structure Compass 用の登録判定。
     * クールダウン（検索成功直後 100 tick）＋ infoOwner で target 変更残骸・持ち越し・チェスト取り出しを弾き、
     * Y は SC が保存する Y=0（getLocatePos 由来）を信用せず {@link YEstimator} で解決する。
     */
    private static void handleStructureCompassFound(ScReading reading, Level level,
                                                    boolean priming, boolean onCooldown) {
        if (!Config.STRUCTURES.get()) return;
        String dimId = reading.dimension().location().toString();
        if (!SeenKeys.shouldRegisterStructureCompass(
                dimId, reading.structureId(), reading.x(), reading.z(), priming, onCooldown)) {
            if (!priming && !onCooldown && SeenKeys.shouldLogNoCooldown(dimId, reading.x(), reading.z())) {
                CompassToMapFtb.LOGGER.debug(
                        "Ignoring Structure Compass info at ({}, {}) in {} for {} (not on locate cooldown)",
                        reading.x(), reading.z(), dimId, reading.structureId());
            }
            return;
        }

        Discovery d = new Discovery(
                Discovery.Kind.STRUCTURE_COMPASS,
                reading.structureId(),
                reading.x(),
                reading.z(),
                reading.dimension());
        int y = reading.dimension().equals(level.dimension())
                ? YEstimator.estimate(level, reading.x(), reading.z(), reading.structureId(), false)
                : YEstimator.fallback(dimId, reading.structureId(), false);
        FtbWaypointSink.offer(d, y);
    }

    private record ScReading(String structureId, int x, int z, ResourceKey<Level> dimension) {}

    /**
     * Explorer's Compass の DataComponent 読み出しをここに閉じ込める。
     * EC が classpath に無い（未導入）場合は最初の呼び出しで {@link Throwable} を捕まえて
     * {@code available} を恒久的に false にし、以後は何もしない。
     */
    private static final class ECInner {
        private static volatile boolean available = true;

        static void tryHandle(ItemStack stack, Level level, ResourceKey<Level> dimension, boolean priming) {
            if (!available) return;

            String structureId;
            Integer x;
            Integer z;
            try {
                if (!(stack.getItem() instanceof com.chaosthedude.explorerscompass.items.ExplorersCompassItem)) {
                    return;
                }
                Integer state = stack.get(com.chaosthedude.explorerscompass.ExplorersCompass.COMPASS_STATE_COMPONENT);
                if (state == null || state != com.chaosthedude.explorerscompass.util.CompassState.FOUND.getID()) {
                    return;
                }
                structureId = stack.get(com.chaosthedude.explorerscompass.ExplorersCompass.STRUCTURE_ID_COMPONENT);
                x = stack.get(com.chaosthedude.explorerscompass.ExplorersCompass.FOUND_X_COMPONENT);
                z = stack.get(com.chaosthedude.explorerscompass.ExplorersCompass.FOUND_Z_COMPONENT);
            } catch (Throwable t) {
                available = false;
                CompassToMapFtb.LOGGER.warn(
                        "Explorer's Compass API mismatch or class missing. Structure detection disabled until restart: {}",
                        t.toString());
                return;
            }
            handleFound(Discovery.Kind.STRUCTURE, structureId, x, z, dimension, level, priming);
        }
    }

    /**
     * Nature's Compass の DataComponent 読み出しをここに閉じ込める。ECInner と同じ理由・同じ形。
     */
    private static final class NCInner {
        private static volatile boolean available = true;

        static void tryHandle(ItemStack stack, Level level, ResourceKey<Level> dimension, boolean priming) {
            if (!available) return;

            String biomeId;
            Integer x;
            Integer z;
            try {
                if (!(stack.getItem() instanceof com.chaosthedude.naturescompass.items.NaturesCompassItem)) {
                    return;
                }
                Integer state = stack.get(com.chaosthedude.naturescompass.NaturesCompass.COMPASS_STATE);
                if (state == null || state != com.chaosthedude.naturescompass.util.CompassState.FOUND.getID()) {
                    return;
                }
                biomeId = stack.get(com.chaosthedude.naturescompass.NaturesCompass.BIOME_ID);
                x = stack.get(com.chaosthedude.naturescompass.NaturesCompass.FOUND_X);
                z = stack.get(com.chaosthedude.naturescompass.NaturesCompass.FOUND_Z);
            } catch (Throwable t) {
                available = false;
                CompassToMapFtb.LOGGER.warn(
                        "Nature's Compass API mismatch or class missing. Biome detection disabled until restart: {}",
                        t.toString());
                return;
            }
            handleFound(Discovery.Kind.BIOME, biomeId, x, z, dimension, level, priming);
        }
    }

    /**
     * Structure Compass の DataComponent 読み出しだけをここに閉じ込める。
     * 呼び出し元の {@code catch (LinkageError | RuntimeException)} により API 不一致時は恒久サスペンドする。
     */
    private static final class SCInner {
        static ScReading readFound(ItemStack stack) {
            if (!(stack.getItem() instanceof com.mrbysco.structurecompass.items.StructureCompassItem)) {
                return null;
            }
            if (!stack.has(com.mrbysco.structurecompass.registry.StructureComponents.STRUCTURE_INFO.get())) {
                return null;
            }
            com.mrbysco.structurecompass.component.StructureInfo info =
                    stack.get(com.mrbysco.structurecompass.registry.StructureComponents.STRUCTURE_INFO.get());
            net.minecraft.resources.ResourceLocation structureRl =
                    stack.get(com.mrbysco.structurecompass.registry.StructureComponents.STRUCTURE.get());
            if (info == null || structureRl == null) return null;
            net.minecraft.core.BlockPos pos = info.pos();
            ResourceKey<Level> scDim = info.dimension();
            if (pos == null || scDim == null) return null;
            String id = structureRl.toString();
            if (id.isEmpty()) return null;
            return new ScReading(id, pos.getX(), pos.getZ(), scDim);
        }
    }
}
