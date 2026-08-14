package com.gtohugebusfix;

import net.minecraft.world.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import appeng.api.stacks.AEItemKey;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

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
 *       → CustomItemStackHandler.insert             // ← 巨型總線 0.5.6-beta 沒覆寫這個
 * </pre>
 *
 * 基底 {@code insert} 把物品寫進 {@code CustomItemStackHandler.stacks[]} 陣列——那個陣列巨型總線
 * <b>從來不讀、不顯示、也不寫進存檔</b>（{@code writeData} 只序列化 stack+count）。AE2 卻收到
 * 「已插入」的回報並把料從網路扣掉 → <b>物品憑空消失</b>。用管道／傳送帶塞會走 {@code insertItem}
 * （有正確覆寫），所以只有經過超立方／樣板供應器等 AE2 路徑才中。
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

    /** 目標 handler 類別全名。用字串比對，不需要 gtocore 進 classpath。 */
    private static final String HUGE_BUS_HANDLER =
            "com.gtocore.common.machine.multiblock.part.HugeBusPartMachine$HugeCustomItemStackHandler";

    /** 前 N 次修正印詳細記錄，方便在 latest.log 確認修復真的生效。 */
    private static final int VERBOSE_LIMIT = 5;

    private static final AtomicLong FIXED = new AtomicLong();

    /** 掛點存活旗標。故意用普通 volatile boolean 而非計數器——insertExternal 是熱路徑。 */
    private static volatile boolean alive;

    private HugeBusFix() {}

    public static void logLoaded() {
        LOG.info("[hugebusfix] 已載入：修 AE2／超立方推料進巨型輸入總線被吃掉。等待第一次 insertExternal 以確認 mixin 生效。");
    }

    /** 掛點被呼叫過就印一次，證明 mixin 真的套用到 gtceu（GTO 環境有過 mixin 無聲失效的前例）。 */
    public static void noteAlive() {
        if (!alive) {
            alive = true;
            LOG.info("[hugebusfix] mixin 已生效（CustomItemStackHandler.insertExternal 已攔截）。");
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
                LOG.info("[hugebusfix] 導回巨型輸入總線 insertItem：{} 請求 {} 實收 {}（第 {} 次；只印前 {} 次）",
                        key.getId(), amount, inserted, n, VERBOSE_LIMIT);
            }
        }
        return inserted;
    }
}
