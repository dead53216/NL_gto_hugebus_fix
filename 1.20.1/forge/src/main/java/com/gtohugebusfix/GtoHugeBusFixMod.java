package com.gtohugebusfix;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * 獨立修復 mod：不改 GTOCore、不動 gtolib。
 *
 * <p>修「AE2／超立方體發生器把物品推進巨型輸入總線時物品被吃掉」。根因與修法見 {@link HugeBusFix}。
 */
@Mod(GtoHugeBusFixMod.MODID)
public final class GtoHugeBusFixMod {

    public static final String MODID = "gto_hugebus_fix";

    public GtoHugeBusFixMod() {
        HugeBusFix.logLoaded();
        // 自檢排在 ServerStarting：這時已離開 mod 載入階段，log 一定出得來，
        // 且 gtceu / gtocore 的類都已經可以載入（自檢要 Class.forName 它們）。
        MinecraftForge.EVENT_BUS.addListener(GtoHugeBusFixMod::onServerStarting);
    }

    private static void onServerStarting(ServerStartingEvent event) {
        HugeBusFix.selfCheck();
    }
}
