package com.gtohugebusfix;

import net.minecraft.world.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import appeng.api.stacks.AEItemKey;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 修復邏輯本體。掛點在 {@code mixin.CustomItemStackHandlerMixin}（掛 gtceu，不掛 gtocore）。
 *
 * <p><b>Bug</b>：巨型輸入總線（{@code HugeBusPartMachine$HugeCustomItemStackHandler}）自己用
 * {@code stack} + {@code count} 兩個欄位存料，並覆寫了 {@code getStackInSlot} / {@code insertItem} /
 * {@code extractItem} / {@code writeData} 等。但 <b>AE2 的插入走另一條路</b>：
 *
 * <pre>
 * ExternalStorageFacade$ItemHandlerMEFacade.insertExternal
 *   → NotifiableItemStackHandler.insertExternal
 *     → CustomItemStackHandler.insertExternal        // 迴圈呼叫虛擬方法 insert(i, key.getReadOnlyStack(), amount, sim)
 *       → CustomItemStackHandler.insert
 * </pre>
 *
 * 0.5.6-beta 的巨型總線<b>沒有覆寫 {@code insert}</b>，於是落到基底實作，物品被寫進
 * {@code CustomItemStackHandler.stacks[]}——那個陣列巨型總線<b>從來不讀、不顯示、也不寫進存檔</b>
 * （{@code writeData} 只序列化 stack+count）。AE2 卻收到「已插入」的回報並把料從網路扣掉
 * → <b>物品憑空消失</b>。用管道／傳送帶塞會走 {@code insertItem}（有正確覆寫），所以只有
 * 經過超立方／樣板供應器等 AE2 路徑才中。
 *
 * <p>新版 GTOCore 補了 {@code insert} 覆寫，但空倉分支只寫 {@code this.count = amount}，沒把數量同步回
 * {@code this.stack}——而傳進來的 {@code AEItemKey.getReadOnlyStack()} 數量恆為 1，於是變成
 * {@code count=N} 但 {@code stack} 只有 1 個，之後全量取出／拆機一樣少掉 N-1 個。
 *
 * <p><b>修法</b>：攔截 {@code insertExternal}，只在對象是巨型總線時，改用它自己正確的
 * {@code insertItem}（數量帶在 ItemStack 上），完全繞開兩版的 {@code insert}。對其他 handler 不做任何事。
 */
public final class HugeBusFix {

    private static final Logger LOG = LogManager.getLogger("gtohugebusfix");

    /** mixin 掛點所在類別。 */
    private static final String GTCEU_HANDLER = "com.gregtechceu.gtceu.api.transfer.item.CustomItemStackHandler";

    /** 對照組探針掛點（AE2 側，純標記不改行為）。 */
    private static final String AE2_FACADE = "appeng.me.storage.ExternalStorageFacade";

    /** 目標 handler 類別全名。用字串比對，不需要 gtocore 進 classpath。 */
    private static final String HUGE_BUS_HANDLER =
            "com.gtocore.common.machine.multiblock.part.HugeBusPartMachine$HugeCustomItemStackHandler";

    /** 前 N 次修正印詳細記錄。 */
    private static final int VERBOSE_LIMIT = 5;

    private static final AtomicLong FIXED = new AtomicLong();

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
        report("[hugebusfix] 已載入 v1.0.2：修 AE2／超立方推料進巨型輸入總線被吃掉。進世界時會印自檢結果。");
    }

    /**
     * 進世界時跑。<b>直接斷定 mixin 有沒有套用</b>（不靠攔截記錄這種間接證據），
     * 順便回報這份 GTOCore 屬於哪個 bug 變體。
     */
    public static void selfCheck() {
        ClassLoader cl = HugeBusFix.class.getClassLoader();

        try {
            Class<?> cls = Class.forName(GTCEU_HANDLER, false, cl);
            if (HugeBusFixApplied.class.isAssignableFrom(cls)) {
                report("[hugebusfix] 自檢 1/2：mixin 已套用到 {} ✓ 修復生效中。", GTCEU_HANDLER);
            } else {
                report("[hugebusfix] 自檢 1/2：mixin 沒有套用到 {} ✗ 修復不會生效，請回報這行。", GTCEU_HANDLER);
            }
        } catch (Throwable t) {
            report("[hugebusfix] 自檢 1/2：載入不到 {}（{}）——gtceu 版本或路徑不符？", GTCEU_HANDLER, t.toString());
        }

        try {
            Class<?> cls = Class.forName(AE2_FACADE, false, cl);
            report("[hugebusfix] 自檢 1b/2：對照組——mixin 套用到 AE2 {} = {}（此項 ✓ 而上一項 ✗ ⇒ 問題在 gtceu／GTO 側）。",
                    AE2_FACADE, HugeBusFixAeApplied.class.isAssignableFrom(cls));
        } catch (Throwable t) {
            report("[hugebusfix] 自檢 1b/2：載入不到 {}（{}）。", AE2_FACADE, t.toString());
        }

        try {
            Class<?> cls = Class.forName(HUGE_BUS_HANDLER, false, cl);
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

    public static boolean isHugeBusHandler(Object handler) {
        return HUGE_BUS_HANDLER.equals(handler.getClass().getName());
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
