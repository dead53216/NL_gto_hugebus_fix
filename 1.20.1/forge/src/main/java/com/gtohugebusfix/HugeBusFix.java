package com.gtohugebusfix;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.items.IItemHandler;

import appeng.api.stacks.AEItemKey;


import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * <p><b>Bug 3：分倉把整批料推到用不到的倉（1.4.0 修）。</b>分倉的「一批」原本定義成
 * 「一個 server tick」，但 AE2 一個 tick 可以連推好幾次樣板——實測 1 毫秒內推了 4 次。
 * 第 2 次推送時遮罩還留著第 1 次的，整套材料被擠到後半段的倉，配方讀不到、料就卡死在那裡。
 * 玩家看到的是「ME 扣了料、機器不動」，跟 Bug 1 的被吃掉很像但機制完全不同。
 * 批次邊界的判定見 {@link #insert}。
 *
 * <p><b>修法</b>：在 AE2 的 {@code ExternalStorageFacade} 攔截，只在底下是巨型總線時，
 * 改用標準 {@code IItemHandler.insertItem}（巨型總線對這條有正確覆寫），並且
 * <b>同一批推送內一個巨型總線只收一份</b>。其他容器一律原路放行。
 */
public final class HugeBusFix {

    /** 與 {@code VERSION} 檔的 CURRENT_VERSION 同步；印在載入訊息與自檢 3/4，方便對照回報。 */
    static final String VERSION = "1.4.0";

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

    /**
     * 三個流水號，只用來編號、不設上限。
     *
     * <p>診斷全部集中在自己的檔案（32 MB 輪替），沒有「別洗爆共用 log」的顧慮了。
     * 1.1.0／1.2.x 的上限（導回 5 筆、警告各 20 筆）在實測中反而是致命傷：
     * 一次樣板推送就把 5 筆用光，之後整場遊戲什麼都查不到。
     */
    private static final AtomicLong FIXED = new AtomicLong();
    private static final AtomicLong MISMATCH = new AtomicLong();
    private static final AtomicLong DESYNC = new AtomicLong();

    /**
     * 已經印過的「容器形狀」。認出與放行都靠它限流：同一種形狀只印一次。
     *
     * <p>1.0.4 的認出訊息沒有任何上限，實測一場 2.5 小時的遊戲印了 301 行完全相同的內容
     * （AE2 會不斷重建 {@code ExternalStorageFacade}，每個新實例都重跑一次判定）。
     * 那等於把真正該看的訊息淹掉。
     */
    private static final Set<String> SEEN_SHAPES = ConcurrentHashMap.newKeySet();

    private static final Map<Class<?>, Field> HANDLER_FIELD = new ConcurrentHashMap<>();

    /** 讀回驗證用：從外層 handler 找到真正存料的那個（gtceu 的 {@code storage} 欄位）。 */
    private static final Map<Class<?>, Field> STORAGE_FIELD = new ConcurrentHashMap<>();
    private static final Set<Class<?>> NO_STORAGE = ConcurrentHashMap.newKeySet();

    /** 讀回驗證用：存料 handler 的權威數量欄位 {@code long count}（兩個 GTOCore 變體都有）。 */
    private static final Map<Class<?>, Field> COUNT_FIELD = new ConcurrentHashMap<>();
    private static final Set<Class<?>> NO_COUNT = ConcurrentHashMap.newKeySet();

    /** 取 tick 用（批次邊界見 {@link #insert}）。ServerStopped 會清掉，避免留住舊 server。 */
    private static volatile MinecraftServer server;

    private HugeBusFix() {}

    /** 一份 facade 的插入路線，由 mixin 的 {@code @Unique} 欄位快取，只算一次。 */
    public static final class Route {

        private final IItemHandler[] parts;
        private final boolean[] hugeBus;
        /** 本批已經收過料的巨型總線位元遮罩。 */
        private long used;
        private int batchTick = Integer.MIN_VALUE;
        /** 本批第一個插入的物品；再看到它就是樣板重頭推＝新的一批。 */
        private AEItemKey batchFirstKey;
        /** 本批已經插了幾筆；為 0 時第一個物品還沒定下來，不能拿來判斷重頭。 */
        private int batchInserts;

        private Route(IItemHandler[] parts, boolean[] hugeBus) {
            this.parts = parts;
            this.hugeBus = hugeBus;
        }
    }

    /**
     * 寫一行診斷。全部進 {@code logs/hugebusfix.log}——不再分「重要的也寫 latest.log」，
     * 那只會讓看 latest.log 的人拿到殘缺版本，同一件事還要維護兩套判斷。
     * 只有獨立檔寫不出來時才退回 log4j（見 {@link HugeBusLog}）。
     */
    private static void report(String fmt, Object... args) {
        HugeBusLog.line(fmt, args);
    }

    public static void logLoaded() {
        report("[hugebusfix] 已載入 v{}：修 AE2／超立方推料進巨型輸入總線（被吃掉＋同種材料沒分倉）。"
                + "進世界時會印四行自檢，其中 2/4 決定這個 GTOCore 版本上修復是否安全。", VERSION);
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

    /**
     * 進世界時跑。用標記介面<b>直接斷定</b> mixin 有沒有套用，並印出足以判斷 GTOCore 變體的環境指紋。
     *
     * <p><b>2/4 是最重要的一行。</b>本 mod 的修法是「把 AE2 的插入導去 {@code insertItem}」，
     * 而那條路只有在存料 handler <b>自己覆寫了 {@code insertItem}</b> 時才正確：
     *
     * <ul>
     *   <li>0.5.6-beta：覆寫 {@code insertItem}（沒覆寫 {@code insert}）→ 修復有效。</li>
     *   <li>較新版：覆寫 {@code insert}（<b>沒覆寫 {@code insertItem}</b>）→ 落到 gtceu 基底
     *       {@code CustomItemStackHandler.insertItem}，那裡 {@code getStackLimit = min(getSlotLimit,
     *       maxStackSize)} 把巨型總線壓成 64，而且結尾的 {@code onContentsChanged} 是虛擬呼叫，
     *       會被新版覆寫成 {@code count = stacks[0].getCount()} → 權威數量被壓回 ≤64。<b>物品被吃掉。</b></li>
     * </ul>
     */
    public static void selfCheck() {
        resetSession();
        ClassLoader cl = HugeBusFix.class.getClassLoader();

        try {
            Class<?> cls = Class.forName(AE2_FACADE, false, cl);
            if (HugeBusFixAeApplied.class.isAssignableFrom(cls)) {
                report("[hugebusfix] 自檢 1/4：mixin 已套用到 {} ✓ 修復生效中。", AE2_FACADE);
            } else {
                report("[hugebusfix] 自檢 1/4：mixin 沒有套用到 {} ✗ 修復不會生效，請回報這行。", AE2_FACADE);
            }
        } catch (Throwable t) {
            report("[hugebusfix] 自檢 1/4：載入不到 {}（{}）。", AE2_FACADE, t.toString());
        }

        try {
            Class<?> cls = Class.forName(HUGE_BUS_STORAGE, false, cl);
            boolean overridesInsert = false;
            boolean overridesInsertItem = false;
            for (Method m : cls.getDeclaredMethods()) {
                if ("insert".equals(m.getName()) && m.getParameterCount() == 4) overridesInsert = true;
                if ("insertItem".equals(m.getName()) && m.getParameterCount() == 3) overridesInsertItem = true;
            }
            if (overridesInsertItem) {
                report("[hugebusfix] 自檢 2/4：handler 覆寫 insert={}、insertItem=true"
                        + " → 0.5.6-beta 變體。本 mod 導去的 insertItem 是正確覆寫，修復有效。",
                        overridesInsert);
            } else {
                report("[hugebusfix] 自檢 2/4：handler 覆寫 insert={}、insertItem=false"
                        + " → ⚠⚠ 新版變體，本 mod 在這個 GTOCore 上會造成物品被吃掉。"
                        + "修法一律把插入導去 insertItem，而這個變體沒有覆寫它，會落到 gtceu 基底實作："
                        + "上限被壓成 64，且結尾的 onContentsChanged 會把權威 count 覆寫成 stacks[0] 的數量。"
                        + "請暫時移除本 mod（移除後只會退回 GTOCore 自身的少料 bug，比現在輕），並回報這行。",
                        overridesInsert);
            }
        } catch (Throwable t) {
            report("[hugebusfix] 自檢 2/4：載入不到巨型輸入總線 handler（{}）——GTOCore 版本不符？"
                    + "本 mod 將完全不介入，請回報這行。", t.toString());
        }

        report("[hugebusfix] 自檢 3/4：gtocore={}、gtceu={}、ae2={}、本 mod=v{}。",
                modVersion("gtocore"), modVersion("gtceu"), modVersion("ae2"), VERSION);

        try {
            Class<?> cls = Class.forName(HUGE_BUS_STORAGE, false, cl);
            StringBuilder sb = new StringBuilder();
            for (Method m : cls.getDeclaredMethods()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(m.getName()).append('/').append(m.getParameterCount());
            }
            report("[hugebusfix] 自檢 4/4：{} 覆寫方法=[{}]。回報問題時請一併附上這行。", cls.getName(), sb);
        } catch (Throwable t) {
            report("[hugebusfix] 自檢 4/4：取不到 handler 方法表（{}）。", t.toString());
        }
    }

    /** 計數與限流每次進世界歸零，讓每個場次都拿得到前幾筆樣本（1.0.4 是整個 JVM 只印一輪）。 */
    private static void resetSession() {
        FIXED.set(0L);
        MISMATCH.set(0L);
        DESYNC.set(0L);
        SEEN_SHAPES.clear();
    }

    private static String modVersion(String modid) {
        try {
            return ModList.get().getModContainerById(modid)
                    .map(c -> c.getModInfo().getVersion().toString())
                    .orElse("未安裝");
        } catch (Throwable t) {
            return "取不到(" + t + ")";
        }
    }

    /**
     * 判斷這個 AE2 facade 底下有沒有巨型輸入總線，有的話把插入路線算好。
     * <b>只在每個 facade 實例上跑一次</b>（結果由 mixin 的 {@code @Unique} 欄位快取）。
     *
     * @return 需要接管就回傳路線，否則回 null（原路放行）。
     */
    public static Route findRoute(Object facade) {
        String facadeName = facade.getClass().getName();
        try {
            Field f = findHandlerField(facade.getClass());
            if (f == null) {
                // 流體 facade（FluidHandlerFacade）本來就沒有 IItemHandler，這是正常的，
                // 只有物品 facade 找不到才代表 AE2 結構與預期不符。
                if (facadeName.contains("Fluid")) {
                    reportShape("nofield|" + facadeName, "原樣放行（流體 facade，正常）：{}", facadeName);
                } else {
                    reportShape("nofield|" + facadeName,
                            "[hugebusfix] ⚠ 原樣放行：{} 裡找不到 IItemHandler 欄位——AE2 結構與本 mod 預期不符，"
                                    + "本 mod 對這個容器完全不介入。請回報這行。", facadeName);
                }
                return null;
            }
            if (!(f.get(facade) instanceof IItemHandler handler)) {
                reportShape("badfield|" + facadeName,
                        "原樣放行：{} 的 {} 欄位不是 IItemHandler（可能只是還沒接上容器）。",
                        facadeName, f.getName());
                return null;
            }

            List<IItemHandler> parts = new ArrayList<>();
            List<Boolean> flags = new ArrayList<>();
            collectParts(handler, parts, flags);

            StringBuilder shape = new StringBuilder();
            int buses = 0;
            for (int i = 0; i < parts.size(); i++) {
                if (flags.get(i)) buses++;
                if (i > 0) shape.append(", ");
                shape.append(parts.get(i).getClass().getName());
            }

            // 1.0.4 這條是靜默 return null：受影響的使用者 log 裡什麼都不會有，
            // 「認不出總線」與「根本沒推料」長得一模一樣。現在一定留下痕跡。
            //
            // 但絕大多數放行都是<b>正常的</b>——普通輸入／輸出總線用的是 gtceu 基底的
            // NotifiableItemStackHandler，本來就不該介入。1.1.0 對這些也喊「請回報這行」，
            // 等於把正常機器標成災情。只有類名帶 Huge 卻對不上內建字串（＝GTOCore 改過名）
            // 才是真的要人回報。
            if (buses == 0) {
                boolean looksHuge = shape.indexOf("Huge") >= 0;
                if (looksHuge) {
                    reportShape("nobus|" + shape,
                            "[hugebusfix] ⚠ 疑似巨型輸入總線但認不出來，只好原樣放行：{}。子 handler=[{}]。"
                                    + "類名帶 Huge 卻對不上本 mod 內建的字串（內建：{}）"
                                    + "＝這個 GTOCore 版本改過類名，修復對你完全沒有生效——請回報這行。",
                            facadeName, shape, HUGE_BUS_STORAGE);
                } else {
                    // 正常情況，只寫獨立日誌檔，不吵 latest.log。
                    reportShape("nobus|" + shape,
                            "原樣放行（非巨型總線，正常）：{}｜子 handler=[{}]", facadeName, shape);
                }
                return null;
            }

            IItemHandler[] pa = parts.toArray(new IItemHandler[0]);
            boolean[] fa = new boolean[flags.size()];
            for (int i = 0; i < fa.length; i++) {
                fa[i] = flags.get(i);
            }
            Route route = new Route(pa, fa);
            reportShape("ok|" + shape,
                    "[hugebusfix] 認出巨型輸入總線：{} 個子 handler，其中 {} 個是巨型總線，"
                            + "這個容器的 AE2 插入改走 insertItem。子 handler=[{}]（同形狀只印一次）。",
                    pa.length, buses, shape);
            probeVerifier(route, shape.toString());
            return route;
        } catch (Throwable t) {
            reportShape("fail|" + facadeName + "|" + t,
                    "[hugebusfix] 判定 facade {} 失敗（{}）——保守起見原樣放行。", facadeName, t.toString());
            return null;
        }
    }

    /**
     * 認出總線的當下就試讀一次權威庫存，把結果印進 latest.log。
     *
     * <p><b>為什麼一定要有這行。</b>讀回驗證只在對不上時才出聲，所以「沒有警告」有兩種
     * 完全相反的意思：真的沒問題，或者<b>驗證根本沒跑</b>（讀不到 {@code storage}／
     * {@code count} 欄位時 {@code storedOf} 回 -1，{@code verify} 直接跳過，一聲不吭）。
     * 少了這個正面訊號，就會拿「沒有警告」去推論「插入路徑沒問題」——那是無效推論。
     */
    private static void probeVerifier(Route route, String shape) {
        int ok = 0;
        int fail = 0;
        String firstFail = null;
        for (int p = 0; p < route.parts.length; p++) {
            if (!route.hugeBus[p]) continue;
            if (storedOf(route.parts[p]) >= 0L) {
                ok++;
            } else {
                fail++;
                if (firstFail == null) firstFail = route.parts[p].getClass().getName();
            }
        }
        if (fail == 0) {
            reportShape("probe|" + shape,
                    "[hugebusfix] 讀回驗證：可用 ✓ {} 個巨型總線的權威 count 都讀得到。"
                            + "之後若沒有『讀回驗證不符』的警告，才代表插入真的都如實入帳。", ok);
        } else {
            reportShape("probe|" + shape,
                    "[hugebusfix] ⚠ 讀回驗證：不可用！{} 個巨型總線讀不到權威 count（可讀 {} 個，"
                            + "第一個失敗的 handler={}）。這些倉的插入無法驗證，"
                            + "「沒有警告」不代表沒事——請回報這行。", fail, ok, firstFail);
        }
    }

    /** 同一種容器形狀只印一次，避免 AE2 反覆重建 facade 時洗版。 */
    private static void reportShape(String key, String fmt, Object... args) {
        if (SEEN_SHAPES.add(key)) report(fmt, args);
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
     * <p><b>分倉規則</b>：同一批推送內，已經收過料的巨型總線會被跳過，逼第二份相同材料落到
     * 下一個空倉——裝配線要求「第 i 格進第 i 倉」。跳過後若還有剩，再<b>不設限跑一次</b>補完，
     * 確保收到的量不會比不分倉時少（不製造新的吞物品）。
     *
     * <p><b>「一批」怎麼認（1.4.0 修正）。</b>1.0.4～1.3.0 把「一批」定義成「一個 server tick」，
     * <b>那是錯的</b>：AE2 一個 tick 內可以連推好幾次樣板。實測 log（16 個巨型總線、配方 8 種材料）
     * 在 {@code 14:24:44.763~.764} 這 1 毫秒內推了 4 次：
     *
     * <pre>
     * 第 1 次 → #0..#7   遮罩累積到 11111111        ✓
     * 第 2 次 → #8..#15  遮罩被上一次塞住，整套被擠走 ✗ 配方讀不到，料卡死
     * 第 3 次 → #0..#7   遮罩 16 位全滿，跳過失效，反而正確 ✓
     * 第 4 次 → #0..#7   同上                        ✓
     * </pre>
     *
     * 所以改用「<b>收到的物品等於本批第一個物品</b>」當新一批的訊號——那正是樣板重頭推的樣子。
     * 比對用 {@link AEItemKey#equals}（含 NBT），不能只比 item id：觸發這個 bug 的配方
     * 正是「同種材料其中一個用模具改名以免堆疊」，改名前後 id 相同、只有 NBT 不同。
     */
    public static int insert(Route route, AEItemKey key, int amount, boolean simulate) {
        int tick = currentTick();
        if (!simulate) {
            boolean newTick = tick != route.batchTick;
            boolean restarted = route.batchInserts > 0 && key.equals(route.batchFirstKey);
            if (newTick || restarted) {
                route.batchTick = tick;
                route.used = 0L;
                route.batchFirstKey = key;
                route.batchInserts = 0;
            }
            route.batchInserts++;
        }

        // 讀回驗證用：插入前的權威庫存，以及每個子 handler 各自「宣稱」收下多少。
        long[] claimed = simulate ? null : new long[route.parts.length];
        long[] before = simulate ? null : snapshot(route);

        ItemStack remaining = key.toStack(amount);
        long mask = route.used;
        if (mask != 0L) {
            remaining = run(route, remaining, simulate, mask, claimed);
        }
        if (!remaining.isEmpty()) {
            remaining = run(route, remaining, simulate, 0L, claimed);
        }

        int inserted = amount - remaining.getCount();
        if (!simulate) {
            long[] after = verify(route, key, before, claimed);
            if (inserted > 0) {
                // 不設印量上限：診斷全在自己的檔案裡，32MB 輪替顧著大小。
                // 1.1.0 壓在前 5 筆，而一次樣板推送就可能在同一個 tick 內用光，
                // 之後整場遊戲的插入一律沒有痕跡——要查物品去向就是查不到。
                report("導回 #{}：{} 請求 {} 實收 {}（倉遮罩 {}）｜各倉庫存 {}",
                        FIXED.incrementAndGet(), describe(key), amount, inserted,
                        Long.toBinaryString(route.used), busTrace(route, before, after, claimed));
            }
        }
        return inserted;
    }

    /**
     * 物品的記錄用名稱。<b>一定要帶上 NBT 特徵</b>：{@code key.getId()} 只有物品 id，
     * 而觸發分倉問題的配方正是「同種材料其中一個用模具改名以免堆疊」——改名前後 id 一模一樣，
     * 只有 NBT 不同。1.3.0 以前的 log 印不出差別，同一行看不出是哪一份，等於查不下去。
     */
    private static String describe(AEItemKey key) {
        String id = key.getId().toString();
        try {
            ItemStack s = key.toStack(1);
            if (s.getTag() == null) return id;
            return id + "[改名:" + s.getHoverName().getString() + "]";
        } catch (Throwable t) {
            return id + "[NBT?]";
        }
    }

    /** 把「這次插入動到哪些倉、各自從多少變成多少」攤成一行，逐筆記錄用。 */
    private static String busTrace(Route route, long[] before, long[] after, long[] claimed) {
        if (before == null || after == null || claimed == null) return "(無)";
        StringBuilder sb = new StringBuilder();
        for (int p = 0; p < route.parts.length; p++) {
            if (!route.hugeBus[p] || claimed[p] == 0L) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append('#').append(p).append(' ').append(before[p]).append("->").append(after[p])
                    .append("(宣稱+").append(claimed[p]).append(')');
        }
        return sb.length() == 0 ? "(沒有巨型總線收料)" : sb.toString();
    }

    private static ItemStack run(Route route, ItemStack remaining, boolean simulate, long skipMask, long[] claimed) {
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
            int took = before - remaining.getCount();
            if (claimed != null) claimed[p] += took;
            if (isBus && !simulate && took > 0 && busOrdinal < MAX_TRACKED_BUSES) {
                route.used |= 1L << busOrdinal;
            }
        }
        return remaining;
    }

    /* ---------------------------------------------------------------------
     * 讀回驗證
     *
     * 1.0.4 的「實收」完全取自 insertItem 的回傳值，而本 mod 要修的 bug 類別正是
     * 「handler 回報成功但東西沒真的存進去」——等於拿嫌疑犯自己的證詞當證據。
     * 實測 log 裡 301 行「認出」加 5 行「請求 N 實收 N」全部正常，物品照樣消失。
     *
     * 這裡改成插入前後各讀一次總線的權威數量（handler 的 long count 欄位），
     * 跟 insertItem 宣稱收下的量逐個子 handler 對帳，對不上就印。
     * 純觀測，不改變任何插入行為。
     * --------------------------------------------------------------------- */

    /** 每個子 handler 的權威庫存快照；讀不到的位置放 -1。 */
    private static long[] snapshot(Route route) {
        long[] out = new long[route.parts.length];
        for (int p = 0; p < out.length; p++) {
            out[p] = route.hugeBus[p] ? storedOf(route.parts[p]) : -1L;
        }
        return out;
    }

    private static long[] verify(Route route, AEItemKey key, long[] before, long[] claimed) {
        if (before == null || claimed == null) return null;
        long[] after = snapshot(route);

        for (int p = 0; p < route.parts.length; p++) {
            if (!route.hugeBus[p]) continue;
            long b = before[p];
            long a = after[p];
            if (b < 0L || a < 0L) continue; // 讀不到權威數量就不下結論

            long actual = a - b;
            if (actual != claimed[p]) {
                report("[hugebusfix] ⚠ 讀回驗證不符（第 {} 次）：{} 在第 {} 個子 handler 上，"
                        + "insertItem 宣稱收下 {}，但該倉權威庫存 {} → {}（實際變化 {}，差 {}）。handler={}。"
                        + "差值為負代表物品被吃掉了。請把這行連同自檢 2/4、4/4 一起回報。",
                        MISMATCH.incrementAndGet(), describe(key), p, claimed[p], b, a, actual,
                        actual - claimed[p], route.parts[p].getClass().getName());
            }

            // count 與 getStackInSlot(0) 脫同步是「下一次插入會爆掉」的前兆：
            // 基底 insertItem 結尾的 onContentsChanged 在新版變體會做 count = stacks[0].getCount()。
            long api = apiOf(route.parts[p]);
            if (api >= 0L && api != a) {
                report("[hugebusfix] ⚠ 倉內帳目脫同步（第 {} 次）：第 {} 個子 handler 權威 count={}，"
                        + "但 getStackInSlot(0) 回報 {}（差 {}）。handler={}。"
                        + "若這個 GTOCore 變體沒有覆寫 insertItem（見自檢 2/4），"
                        + "下一次插入就會把 count 壓成 {}，中間的差額直接消失。",
                        DESYNC.incrementAndGet(), p, a, api, a - api,
                        route.parts[p].getClass().getName(), api);
            }
        }
        return after;
    }

    /** 巨型總線的權威庫存＝存料 handler 的 {@code long count}。讀不到回 -1。 */
    private static long storedOf(IItemHandler part) {
        try {
            Object storage = storageOf(part);
            if (storage == null) return -1L;
            Field f = countField(storage.getClass());
            return f == null ? -1L : f.getLong(storage);
        } catch (Throwable t) {
            return -1L;
        }
    }

    /** IItemHandler 對外回報的數量。讀不到回 -1。 */
    private static long apiOf(IItemHandler part) {
        try {
            return part.getSlots() < 1 ? -1L : part.getStackInSlot(0).getCount();
        } catch (Throwable t) {
            return -1L;
        }
    }

    /** AE2 拿到的是外層 Notifiable，真正存料的在它的 {@code storage} 欄位；也可能直接就是存料 handler。 */
    private static Object storageOf(Object part) throws IllegalAccessException {
        Class<?> pc = part.getClass();
        if (HUGE_BUS_STORAGE.equals(pc.getName())) return part;

        Field cached = STORAGE_FIELD.get(pc);
        if (cached != null) return cached.get(part);
        if (NO_STORAGE.contains(pc)) return null;

        for (Class<?> c = pc; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                // 每個欄位各自 try：1.2.0 是整段共用一個 try，只要某個欄位的
                // setAccessible／get 丟例外，後面真正要找的 storage 就永遠掃不到，
                // 而且外層 catch 會把它變成「讀不到」→ 讀回驗證整個靜默跳過。
                try {
                    f.setAccessible(true);
                    Object v = f.get(part);
                    if (v != null && HUGE_BUS_STORAGE.equals(v.getClass().getName())) {
                        STORAGE_FIELD.put(pc, f);
                        return v;
                    }
                } catch (Throwable ignored) {
                    // 這個欄位讀不到不代表別的也讀不到，繼續掃。
                }
            }
        }
        NO_STORAGE.add(pc);
        return null;
    }

    private static Field countField(Class<?> cls) {
        Field cached = COUNT_FIELD.get(cls);
        if (cached != null) return cached;
        if (NO_COUNT.contains(cls)) return null;

        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType() == long.class && "count".equals(f.getName())) {
                    f.setAccessible(true);
                    COUNT_FIELD.put(cls, f);
                    return f;
                }
            }
        }
        NO_COUNT.add(cls);
        return null;
    }
}
