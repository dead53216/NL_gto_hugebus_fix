package com.gtohugebusfix.mixin;

import com.gtohugebusfix.HugeBusFixAeApplied;

import appeng.me.storage.ExternalStorageFacade;

import org.spongepowered.asm.mixin.Mixin;

/**
 * 純探針，<b>不改任何行為</b>：只把空標記介面加到 AE2 的 {@code ExternalStorageFacade} 上，
 * 讓自檢能判斷「掛 appeng 到底行不行」，用來和 gtceu 那個掛點對照。理由見 {@link HugeBusFixAeApplied}。
 */
@Mixin(value = ExternalStorageFacade.class, remap = false)
public abstract class ExternalStorageFacadeMixin implements HugeBusFixAeApplied {}
