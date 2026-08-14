package com.gtohugebusfix;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import appeng.api.stacks.AEItemKey;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 修復邏輯本體。掛點在 {@code mixin.ExternalStorageFacadeMixin}（掛 AE2）。
 *
 * <p><b>Bug 1：物品被吃掉。</b>巨型輸入總線（{@code HugeBusPartMachine$HugeCustomItemStackHandler}）
 * 自己用 {@code stack} + {@code count} 兩個欄位存料，並覆寫了 {@code getStackInSlot} /
 * {@code insertItem} / {@code extractItem} / {@code writeData} 等。但 <b>AE2 的插入走另一條路</b>：
 *
 * <pre>
 * ExternalStorageFacade.insert
 *   → ExternalStorageFacade$ItemHandlerMEFacade.insertExternal      (appeng)
 *     → NotifiableItemStackHandler.insertExternal                   (gtceu)
 *       → CustomItemStackHandler.insertExternal                     (gtceu)
 *           // 迴圈呼叫虛擬方法 insert(i, key.getReadOnlyStack(), amount, sim)
 *         → CustomItemStackHandler.insert                           (gtceu 基底)
 * </pre>
 *
 * 0.5.6-beta 的巨型總線<b>沒有覆寫 {@code insert}</b>（遊戲內自檢實證），落到基底實作後物品被寫進
 * {@code CustomItemStackHandler.stacks[]}——那個陣列巨型總線<b>從來不讀、不顯示、也不存檔</b>。
 * AE2 卻收到「已插入」的回報並把料從網路扣掉 → 物品憑空消失。而且基底 {@code insert} 上限是
 * {@code min(getSlotLimit(0)=Integer.MAX_VALUE, maxStackSize=64)}，幽靈槽填到 64 後一律回 0
 * → AE2 認為沒空間而<b>完全停止推料</b>。先吃掉、後不發送，是同一個 bug 的兩段。
 *
 * <p>新版 GTOCore 補了 {@code insert} 覆寫，但空倉分支只寫 {@code this.count = amount}，沒把數量同步回
 * {@code this.stack}（傳進來的 {@code AEItemKey.getReadOnlyStack()} 數量恆為 1），之後全量取出／拆機
 * 一樣少掉 N-1 個。兩版都靠本 mod 繞過。
 *
 * <p><b>Bug 2：同種材料沒有分倉。</b>裝配線要求「第 i 格材料進第 i 個輸入倉」。配方有兩格相同材料時，
 * AE2 會<b>分兩次</b>插入（{@code AEProcessingPattern.pushInputsToExternalInventory}：
 * {@code sparseInputs.length != inputs.length} 時逐格 {@code pushInput}），但巨型總線容量無上限，
 * 兩次都被同一個倉吃光 → 第二個倉永遠空著，配方不成立。
 * 修 Bug 1 之前這個問題被「基底 insert 上限 64」意外遮住了。
 *
 * <p><b>修法</b>：在 AE2 的 {@code ExternalStorageFacade} 攔截，只在底下是巨型總線時，
 * 改用標準 {@code IItemHandler.insertItem}（巨型總線對這條有正確覆寫），並且
 * <b>同一批推送內一個巨型總線只收一份</b>。其他容器一律原路放行。
 */
public final class HugeBusFix {

    private static final Logger LOG = LogManager.getLogger("gtohugebusfix");

    /** 修復掛點所在類別（AE2 側）。 */
    private static final String AE2_FACADE = "appeng.me.storage.ExternalStorageFacade";

    /** 巨型輸入總線的兩層 handler：AE2 拿到的是外層 Notifiable，內層才是真正存料的那個。 */
    private static final String HUGE_BUS_NOTIFIABLE =
            "com.gtocore.common.machine.multiblock.part.HugeBusPartMachine$HugeNotifiableItemStackHandler";
    private static final String HUGE_BUS_STORAGE =
            "com.gtocore.common.machine.multiblock.part.HugeBusPartMachine$HugeCustomItemStackHandler";

    /** 多方塊把各 part 的 handler 併成這個；已驗證它是按 handlers[] 陣列順序累加 slot。 */
    private static final String ITEM_HANDLER_LIST = "com.gregtechceu.gtceu.api.transfer.item.ItemHandlerList";

    /** 分倉互斥最多追蹤這麼多個巨型總線（用 long 當位元遮罩）。超過的一律不設限。 */
    private static final int MAX_TRACKED_BUSES = 64;

    private static final int VERBOSE_LIMIT = 5;

    private static final AtomicLong FIXED = new AtomicLong();

    private static final Map<Class<?>, Field> HANDLER_FIELD = new ConcurrentHashMap<>();

    /** 取 tick 用；「同一批推送」＝同一個 server tick。ServerStopped 會清掉，避免留住舊 server。 */
    private static volatile MinecraftServer server;

    private HugeBusFix() {}

    /** 一份 facade 的插入路線，由 mixin 的 {@code @Unique} 欄位快取，只算一次。 */
    public static final class Route {

        private final IItemHandler[] parts;
        private final boolean[] hugeBus;
        /** 本批（同一 tick）已經收過料的巨型總線位元遮罩。 */
        private long used;
        private int batchTick = Integer.MIN_VALUE;

        private Route(IItemHandler[] parts, boolean[] hugeBus) {
            this.parts = parts;
            this.hugeBus = hugeBus;
        }
    }

    /**
     * 一律用 ERROR 級別。GTO 整合包的 log 設定會吞掉 mod 構造子階段的 INFO——同工作區
     * NL_gto_craft_fix 的 {@code [craftfix] 已載入} 就從沒出現在 latest.log / debug.log 裡，
     * 而 NL_wireless_bind_hud 用 ERROR 全程可見。診斷訊息看不到等於沒有。
     */
    private static void report(String fmt, Object... args) {
        LOG.error(fmt, args);
    }

    public static void logLoaded() {
        report("[hugebusfix] 已載入 v1.0.4：修 AE2／超立方推料進巨型輸入總線（被吃掉＋同種材料沒分倉）。進世界時會印自檢結果。");
    }

    public static void setServer(MinecraftServer s) {
        server = s;
    }

    public static void clearServer() {
        server = null;
    }

    private static int currentTick() {
        MinecraftServer s = server;
        return s != null ? s.getTickCount() : 0;
    }

    /** 進世界時跑。用標記介面<b>直接斷定</b> mixin 有沒有套用，順便回報這份 GTOCore 的 bug 變體。 */
    public static void selfCheck() {
        ClassLoader cl = HugeBusFix.class.getClassLoader();

        try {
            Class<?> cls = Class.forName(AE2_FACADE, false, cl);
            if (HugeBusFixAeApplied.class.isAssignableFrom(cls)) {
                report("[hugebusfix] 自檢 1/2：mixin 已套用到 {} ✓ 修復生效中。", AE2_FACADE);
            } else {
                report("[hugebusfix] 自檢 1/2：mixin 沒有套用到 {} ✗ 修復不會生效，請回報這行。", AE2_FACADE);
            }
        } catch (Throwable t) {
            report("[hugebusfix] 自檢 1/2：載入不到 {}（{}）。", AE2_FACADE, t.toString());
        }

        try {
            Class<?> cls = Class.forName(HUGE_BUS_STORAGE, false, cl);
            boolean overridesInsert = false;
            for (Method m : cls.getDeclaredMethods()) {
                if ("insert".equals(m.getName()) && m.getParameterCount() == 4) {
                    overridesInsert = true;
                    break;
                }
            }
            report("[hugebusfix] 自檢 2/2：巨型輸入總線 handler 覆寫 insert(int,ItemStack,int,boolean) = {}（{}）。",
                    overridesInsert,
                    overridesInsert ? "新版變體：count 與 stack 數量不同步" : "0.5.6-beta 變體：整批寫進基底幽靈陣列");
        } catch (Throwable t) {
            report("[hugebusfix] 自檢 2/2：載入不到巨型輸入總線 handler（{}）——GTOCore 版本不符？", t.toString());
        }
    }

    /**
     * 判斷這個 AE2 facade 底下有沒有巨型輸入總線，有的話把插入路線算好。
     * <b>只在每個 facade 實例上跑一次</b>（結果由 mixin 的 {@code @Unique} 欄位快取）。
     *
     * @return 需要接管就回傳路線，否則回 null（原路放行）。
     */
    public static Route findRoute(Object facade) {
        try {
            Field f = findHandlerField(facade.getClass());
            if (f == null) return null;
            if (!(f.get(facade) instanceof IItemHandler handler)) return null;

            List<IItemHandler> parts = new ArrayList<>();
            List<Boolean> flags = new ArrayList<>();
            collectParts(handler, parts, flags);

            boolean any = false;
            for (Boolean b : flags) {
                if (b) {
                    any = true;
                    break;
                }
            }
            if (!any) return null;

            IItemHandler[] pa = parts.toArray(new IItemHandler[0]);
            boolean[] fa = new boolean[flags.size()];
            int buses = 0;
            for (int i = 0; i < fa.length; i++) {
                fa[i] = flags.get(i);
                if (fa[i]) buses++;
            }
            report("[hugebusfix] 認出巨型輸入總線：{} 個子 handler，其中 {} 個是巨型總線，這個容器的 AE2 插入改走 insertItem。",
                    pa.length, buses);
            return new Route(pa, fa);
        } catch (Throwable t) {
            report("[hugebusfix] 判定 facade 失敗（{}）——保守起見原樣放行。", t.toString());
            return null;
        }
    }

    /** 攤平成子 handler 序列。ItemHandlerList 是按 handlers[] 順序累加 slot，所以照陣列順序展開即等價。 */
    private static void collectParts(IItemHandler handler, List<IItemHandler> parts, List<Boolean> flags)
                                                                                                          throws IllegalAccessException {
        String name = handler.getClass().getName();
        if (HUGE_BUS_NOTIFIABLE.equals(name) || HUGE_BUS_STORAGE.equals(name)) {
            parts.add(handler);
            flags.add(Boolean.TRUE);
            return;
        }
        if (ITEM_HANDLER_LIST.equals(name)) {
            Object[] subs = readHandlerArray(handler);
            if (subs != null) {
                for (Object s : subs) {
                    if (s instanceof IItemHandler sub) collectParts(sub, parts, flags);
                }
                return;
            }
        }
        parts.add(handler);
        flags.add(Boolean.FALSE);
    }

    private static Object[] readHandlerArray(Object list) throws IllegalAccessException {
        for (Class<?> c = list.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!f.getType().isArray()) continue;
                if (!IItemHandler.class.isAssignableFrom(f.getType().getComponentType())) continue;
                f.setAccessible(true);
                Object arr = f.get(list);
                if (arr == null) continue;
                int len = Array.getLength(arr);
                Object[] out = new Object[len];
                for (int i = 0; i < len; i++) out[i] = Array.get(arr, i);
                return out;
            }
        }
        return null;
    }

    private static Field findHandlerField(Class<?> facadeClass) {
        Field cached = HANDLER_FIELD.get(facadeClass);
        if (cached != null) return cached;

        for (Class<?> c = facadeClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (IItemHandler.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    HANDLER_FIELD.put(facadeClass, f);
                    return f;
                }
            }
        }
        return null;
    }

    /**
     * 取代 {@code insertExternal}：用標準 {@code insertItem} 逐個子 handler 插入，回傳實際接受的數量。
     *
     * <p><b>分倉規則</b>：同一個 server tick 內（＝同一次樣板推送），已經收過料的巨型總線會被跳過，
     * 逼第二份相同材料落到下一個空倉——裝配線要求「第 i 格進第 i 倉」。跳過後若還有剩，
     * 再<b>不設限跑一次</b>補完，確保收到的量不會比不分倉時少（不製造新的吞物品）。
     */
    public static int insert(Route route, AEItemKey key, int amount, boolean simulate) {
        int tick = currentTick();
        if (!simulate && tick != route.batchTick) {
            route.batchTick = tick;
            route.used = 0L;
        }

        ItemStack remaining = key.toStack(amount);
        long mask = route.used;
        if (mask != 0L) {
            remaining = run(route, remaining, simulate, mask);
        }
        if (!remaining.isEmpty()) {
            remaining = run(route, remaining, simulate, 0L);
        }

        int inserted = amount - remaining.getCount();
        if (!simulate && inserted > 0) {
            long n = FIXED.incrementAndGet();
            if (n <= VERBOSE_LIMIT) {
                report("[hugebusfix] 導回巨型輸入總線 insertItem：{} 請求 {} 實收 {}（本批已用倉遮罩 {}；第 {} 次，只印前 {} 次）",
                        key.getId(), amount, inserted, Long.toBinaryString(route.used), n, VERBOSE_LIMIT);
            }
        }
        return inserted;
    }

    private static ItemStack run(Route route, ItemStack remaining, boolean simulate, long skipMask) {
        int busOrdinal = -1;
        for (int p = 0; p < route.parts.length && !remaining.isEmpty(); p++) {
            boolean isBus = route.hugeBus[p];
            if (isBus) busOrdinal++;
            if (isBus && busOrdinal < MAX_TRACKED_BUSES && (skipMask & (1L << busOrdinal)) != 0L) {
                continue;
            }
            IItemHandler part = route.parts[p];
            int before = remaining.getCount();
            int slots = part.getSlots();
            for (int s = 0; s < slots && !remaining.isEmpty(); s++) {
                remaining = part.insertItem(s, remaining, simulate);
            }
            if (isBus && !simulate && remaining.getCount() < before && busOrdinal < MAX_TRACKED_BUSES) {
                route.used |= 1L << busOrdinal;
            }
        }
        return remaining;
    }
}
