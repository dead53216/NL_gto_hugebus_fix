package com.gtohugebusfix;

import net.minecraft.world.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import appeng.api.stacks.AEItemKey;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 修復邏輯本體。掛點在 {@code mixin.ExternalStorageFacadeMixin}（掛 AE2）。
 *
 * <p><b>Bug</b>：巨型輸入總線（{@code HugeBusPartMachine$HugeCustomItemStackHandler}）自己用
 * {@code stack} + {@code count} 兩個欄位存料，並覆寫了 {@code getStackInSlot} / {@code insertItem} /
 * {@code extractItem} / {@code writeData} 等。但 <b>AE2 的插入走另一條路</b>：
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
 * 0.5.6-beta 的巨型總線<b>沒有覆寫 {@code insert}</b>（已由遊戲內自檢實證），於是落到基底實作，
 * 物品被寫進 {@code CustomItemStackHandler.stacks[]}——那個陣列巨型總線<b>從來不讀、不顯示、
 * 也不寫進存檔</b>（{@code writeData} 只序列化 stack+count）。AE2 卻收到「已插入」的回報並把料
 * 從網路扣掉 → <b>物品憑空消失</b>。
 *
 * <p>而且會二段惡化：基底 {@code insert} 的上限是
 * {@code min(getSlotLimit(0)=Integer.MAX_VALUE, stack.getMaxStackSize()=64)}，
 * 幽靈槽被填到 64 之後一律回 0 → AE2 認為「沒空間」而<b>完全停止推料</b>。
 * 那個陣列不存檔，所以重載世界會清空，於是「再吃掉 64 個 → 再堵死」循環。
 *
 * <p>新版 GTOCore 補了 {@code insert} 覆寫，但空倉分支只寫 {@code this.count = amount}，沒把數量同步回
 * {@code this.stack}——而傳進來的 {@code AEItemKey.getReadOnlyStack()} 數量恆為 1，於是變成
 * {@code count=N} 但 {@code stack} 只有 1 個，之後全量取出／拆機一樣少掉 N-1 個。
 *
 * <p><b>修法</b>：在 AE2 的 {@code ExternalStorageFacade} 攔截，只在底下是巨型總線時，改用標準
 * {@code IItemHandler.insertItem} 逐槽插入（巨型總線對這條有正確覆寫），完全繞開兩版的
 * {@code insert}。其他容器一律原樣放行。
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

    /** 多方塊會把多個 part 的 handler 併成這個；裡面有巨型總線就一樣要導回。 */
    private static final String ITEM_HANDLER_LIST = "com.gregtechceu.gtceu.api.transfer.item.ItemHandlerList";

    /** 前 N 次修正印詳細記錄。 */
    private static final int VERBOSE_LIMIT = 5;

    private static final AtomicLong FIXED = new AtomicLong();

    /** facade 類別 → 它持有 IItemHandler 的那個欄位。 */
    private static final Map<Class<?>, Field> HANDLER_FIELD = new ConcurrentHashMap<>();

    private static final Field NOT_FOUND;

    static {
        Field placeholder = null;
        try {
            placeholder = HugeBusFix.class.getDeclaredField("NOT_FOUND");
        } catch (NoSuchFieldException ignored) {
            // 不可能發生；留 null，findHandlerField 會退化成每次都找一遍
        }
        NOT_FOUND = placeholder;
    }

    /**
     * 一律用 ERROR 級別。GTO 整合包的 log 設定會吞掉 mod 構造子階段的 INFO——同工作區
     * NL_gto_craft_fix 的 {@code [craftfix] 已載入} 就從沒出現在 latest.log / debug.log 裡，
     * 而 NL_wireless_bind_hud 用 ERROR 全程可見。診斷訊息看不到等於沒有。
     */
    private static void report(String fmt, Object... args) {
        LOG.error(fmt, args);
    }

    private HugeBusFix() {}

    public static void logLoaded() {
        report("[hugebusfix] 已載入 v1.0.3：修 AE2／超立方推料進巨型輸入總線被吃掉。進世界時會印自檢結果。");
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
     * 判斷這個 AE2 facade 底下是不是巨型輸入總線。<b>只在每個 facade 實例上跑一次</b>
     * （結果由 mixin 的 {@code @Unique} 欄位快取）。
     *
     * @return 要改用 {@code insertItem} 的 handler；不是巨型總線則回 null。
     */
    public static IItemHandler findHugeBusHandler(Object facade) {
        try {
            Field f = findHandlerField(facade.getClass());
            if (f == null) return null;
            Object h = f.get(facade);
            if (!(h instanceof IItemHandler handler)) return null;

            String name = handler.getClass().getName();
            if (HUGE_BUS_NOTIFIABLE.equals(name) || HUGE_BUS_STORAGE.equals(name)) {
                report("[hugebusfix] 認出巨型輸入總線（{}），這個容器的 AE2 插入改走 insertItem。", name);
                return handler;
            }
            // 多方塊合併 handler：整包導回即可，ItemHandlerList.insertItem 會自己路由到正確的子 handler。
            if (ITEM_HANDLER_LIST.equals(name) && containsHugeBus(handler)) {
                report("[hugebusfix] 認出含巨型輸入總線的 ItemHandlerList，這個容器的 AE2 插入改走 insertItem。");
                return handler;
            }
            return null;
        } catch (Throwable t) {
            report("[hugebusfix] 判定 facade 失敗（{}）——保守起見原樣放行。", t.toString());
            return null;
        }
    }

    private static boolean containsHugeBus(Object list) throws IllegalAccessException {
        for (Class<?> c = list.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!f.getType().isArray()) continue;
                f.setAccessible(true);
                Object arr = f.get(list);
                if (arr == null) continue;
                int len = Array.getLength(arr);
                for (int i = 0; i < len; i++) {
                    Object e = Array.get(arr, i);
                    if (e == null) continue;
                    String n = e.getClass().getName();
                    if (HUGE_BUS_NOTIFIABLE.equals(n) || HUGE_BUS_STORAGE.equals(n)) return true;
                }
            }
        }
        return false;
    }

    private static Field findHandlerField(Class<?> facadeClass) {
        Field cached = HANDLER_FIELD.get(facadeClass);
        if (cached != null) return cached == NOT_FOUND ? null : cached;

        Field found = null;
        for (Class<?> c = facadeClass; c != null && c != Object.class && found == null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (IItemHandler.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    found = f;
                    break;
                }
            }
        }
        HANDLER_FIELD.put(facadeClass, found != null ? found : NOT_FOUND);
        return found;
    }

    /**
     * 照 AE2 {@code ExternalStorageFacade$ItemHandlerFacade.insertExternal} 的語意，用標準
     * {@code IItemHandler.insertItem} 逐槽插入，回傳實際接受的數量。
     */
    public static int insertViaItemHandler(IItemHandler handler, AEItemKey key, int amount, boolean simulate) {
        ItemStack remaining = key.toStack(amount);
        int slots = handler.getSlots();
        for (int i = 0; i < slots && !remaining.isEmpty(); i++) {
            remaining = handler.insertItem(i, remaining, simulate);
        }
        int inserted = amount - remaining.getCount();
        if (!simulate) {
            long n = FIXED.incrementAndGet();
            if (n <= VERBOSE_LIMIT) {
                report("[hugebusfix] 導回巨型輸入總線 insertItem：{} 請求 {} 實收 {}（第 {} 次；只印前 {} 次）",
                        key.getId(), amount, inserted, n, VERBOSE_LIMIT);
            }
        }
        return inserted;
    }
}
