package com.gtohugebusfix;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * 獨立修復 mod：不改 GTOCore、不動 gtolib。
 *
 * <p>修「AE2／超立方體發生器推料進巨型輸入總線」的兩個問題：物品被吃掉、同種材料沒有分倉。
 * 根因與修法見 {@link HugeBusFix}。
 */
@Mod(GtoHugeBusFixMod.MODID)
public final class GtoHugeBusFixMod {

    public static final String MODID = "gto_hugebus_fix";

    public GtoHugeBusFixMod() {
        // 先開獨立日誌檔，載入訊息才進得去。
        HugeBusLog.init(HugeBusFix.VERSION);
        HugeBusFix.logLoaded();
        // 自檢排在 ServerStarting：這時已離開 mod 載入階段，log 一定出得來，
        // 且 gtceu / gtocore 的類都已經可以載入（自檢要 Class.forName 它們）。
        MinecraftForge.EVENT_BUS.addListener(GtoHugeBusFixMod::onServerStarting);
        // 停機清掉 server 參照：分倉互斥要靠 tick 判斷「同一批推送」，但 static 欄位強持
        // MinecraftServer 會讓舊世界無法 GC。
        MinecraftForge.EVENT_BUS.addListener(GtoHugeBusFixMod::onServerStopped);
    }

    private static void onServerStarting(ServerStartingEvent event) {
        HugeBusFix.setServer(event.getServer());
        HugeBusFix.selfCheck();
    }

    private static void onServerStopped(ServerStoppedEvent event) {
        HugeBusFix.clearServer();
        // 不關檔：同一次遊戲可能再進世界一次，關掉就沒得寫了。逐行 flush 已保證內容落地。
    }
}
