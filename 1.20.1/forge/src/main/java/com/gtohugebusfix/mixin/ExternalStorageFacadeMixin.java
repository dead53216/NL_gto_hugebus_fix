package com.gtohugebusfix.mixin;

import com.gtohugebusfix.HugeBusFix;
import com.gtohugebusfix.HugeBusFixAeApplied;

import net.minecraftforge.items.IItemHandler;

import appeng.api.config.Actionable;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.me.storage.ExternalStorageFacade;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 修復掛點。<b>掛 AE2（{@code appeng.*}），因為 gtceu 那側掛不上。</b>
 *
 * <p>1.0.0～1.0.2 掛 {@code gtceu} 的 {@code CustomItemStackHandler}，遊戲內自檢三次都回報
 * <b>完全沒套用</b>（字串 {@code targets} 與類別字面量 {@code value} 兩種寫法都試過），
 * 而同一份 jar 內掛 AE2 的對照組探針回報 {@code true} ⇒ 問題在 GTO 那側，不是本 mod 的設定。
 *
 * <p><b>掛點選擇</b>：用 {@code @Redirect} 換掉 {@code insert(...)} 裡呼叫 {@code insertExternal}
 * 的那一下，而不是 {@code @Inject} 到 HEAD 再 cancel——後者會跳過 {@code insert} 尾端的
 * {@code changeListener.run()}（AE2 靠它通知網路內容變動）。
 *
 * <p>判定結果用 {@code @Unique} 欄位<b>快取在 facade 實例上</b>：{@code insert} 是熱路徑
 * （每次 AE2 對外部容器插入都會過），反射只做一次。
 */
@Mixin(value = ExternalStorageFacade.class, remap = false)
public abstract class ExternalStorageFacadeMixin implements HugeBusFixAeApplied {

    @Shadow
    protected abstract int insertExternal(AEKey what, int amount, Actionable mode);

    /** 0 = 尚未判定，1 = 導回 insertItem，2 = 原樣放行。 */
    @Unique
    private int gtohugebusfix$mode;

    @Unique
    private IItemHandler gtohugebusfix$target;

    @Redirect(
            method = "insert(Lappeng/api/stacks/AEKey;JLappeng/api/config/Actionable;Lappeng/api/networking/security/IActionSource;)J",
            at = @At(value = "INVOKE",
                     target = "Lappeng/me/storage/ExternalStorageFacade;insertExternal(Lappeng/api/stacks/AEKey;ILappeng/api/config/Actionable;)I"),
            remap = false)
    private int gtohugebusfix$insertExternal(ExternalStorageFacade self, AEKey what, int amount, Actionable mode) {
        if (gtohugebusfix$mode == 0) {
            gtohugebusfix$target = HugeBusFix.findHugeBusHandler(self);
            gtohugebusfix$mode = gtohugebusfix$target != null ? 1 : 2;
        }
        if (gtohugebusfix$mode == 1 && amount > 0 && what instanceof AEItemKey key) {
            return HugeBusFix.insertViaItemHandler(gtohugebusfix$target, key, amount, mode == Actionable.SIMULATE);
        }
        // 原路放行。被 @Redirect 換掉的是 insert(...) 裡的那個呼叫點，這裡是新的呼叫點，不會遞迴。
        // （insert 裡是 aload_0 → self 就是 this，語意等價。）
        return insertExternal(what, amount, mode);
    }
}
