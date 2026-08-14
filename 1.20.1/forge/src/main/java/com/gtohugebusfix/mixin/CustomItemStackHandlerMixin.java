package com.gtohugebusfix.mixin;

import com.gtohugebusfix.HugeBusFix;
import com.gtohugebusfix.HugeBusFixApplied;

import net.minecraftforge.items.IItemHandler;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;

import com.gregtechceu.gtceu.api.transfer.item.CustomItemStackHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 掛 <b>gtceu</b>（gtocore 內 jarJar 的巢狀 jar，未簽章未 sealed）。
 *
 * <p>{@code insertExternal} 是 AE2 進 GT handler 的<b>唯一</b>入口，且巨型輸入總線在新舊版
 * GTOCore 都沒有覆寫它 → 掛在這裡兩個版本都吃得到。細節見 {@link HugeBusFix}。
 *
 * <p><b>務必用 {@code value = X.class} 類別字面量，不要用 {@code targets = "字串"}。</b>
 * 1.0.0/1.0.1 用字串寫法時，遊戲內自檢確認 mixin <b>完全沒套用</b>，
 * 而且全程零錯誤零警告（Mixin AP 只出過一句 "is public and should be specified in value"）。
 * 同工作區能正常運作的 NL_gto_craft_fix 兩個 mixin 都是類別字面量寫法。
 */
@Mixin(value = CustomItemStackHandler.class, remap = false)
public abstract class CustomItemStackHandlerMixin implements HugeBusFixApplied {
    // implements 會把空標記介面加到目標類上，供 HugeBusFix.selfCheck() 斷定 mixin 是否真的套用。

    @Inject(method = "insertExternal(Lappeng/api/stacks/AEItemKey;ILappeng/api/config/Actionable;)I",
            at = @At("HEAD"), cancellable = true, remap = false)
    private void gtohugebusfix$rerouteHugeBus(AEItemKey key, int amount, Actionable mode,
                                              CallbackInfoReturnable<Integer> cir) {
        // 這是熱路徑（每次 AE2 推料進任何 GT handler 都會過），保持極輕：
        // 只做一次類名比對，其餘一律原樣放行。是否套用改由 selfCheck() 的標記介面判定。
        if (amount <= 0 || !HugeBusFix.isHugeBusHandler(this)) {
            return;
        }
        cir.setReturnValue(HugeBusFix.insertViaItemHandler(
                (IItemHandler) (Object) this, key, amount, mode == Actionable.SIMULATE));
    }
}
