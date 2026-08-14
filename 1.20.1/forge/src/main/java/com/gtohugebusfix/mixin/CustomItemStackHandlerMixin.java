package com.gtohugebusfix.mixin;

import com.gtohugebusfix.HugeBusFix;

import net.minecraftforge.items.IItemHandler;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 掛 <b>gtceu</b>（未簽章、未 sealed 的 jarJar 巢狀 jar），刻意不掛 {@code com.gtocore.*}——
 * 那邊是簽章 jar，同工作區的 NL_gto_craft_fix 已兩度實證 mixin 會無聲失效。
 *
 * <p>{@code insertExternal} 是 AE2 進 GT handler 的<b>唯一</b>入口，且巨型輸入總線在新舊版
 * GTOCore 都沒有覆寫它 → 掛在這裡兩個版本都吃得到。細節見 {@link HugeBusFix}。
 */
@Mixin(targets = "com.gregtechceu.gtceu.api.transfer.item.CustomItemStackHandler", remap = false)
public abstract class CustomItemStackHandlerMixin {

    @Inject(method = "insertExternal(Lappeng/api/stacks/AEItemKey;ILappeng/api/config/Actionable;)I",
            at = @At("HEAD"), cancellable = true, remap = false)
    private void gtohugebusfix$rerouteHugeBus(AEItemKey key, int amount, Actionable mode,
                                              CallbackInfoReturnable<Integer> cir) {
        HugeBusFix.noteAlive();
        if (amount <= 0 || !HugeBusFix.isHugeBusHandler(this)) {
            return;
        }
        cir.setReturnValue(HugeBusFix.insertViaItemHandler(
                (IItemHandler) (Object) this, key, amount, mode == Actionable.SIMULATE));
    }
}
