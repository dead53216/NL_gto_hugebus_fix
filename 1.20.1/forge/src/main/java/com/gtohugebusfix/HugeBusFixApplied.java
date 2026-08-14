package com.gtohugebusfix;

/**
 * 空標記介面。mixin 會把它加到 gtceu 的 {@code CustomItemStackHandler} 上，
 * 自檢就能用 {@code isAssignableFrom} <b>直接斷定 mixin 到底有沒有套用</b>——
 * 不必靠「有沒有印出攔截記錄」這種會被「剛好沒觸發」混淆的間接證據。
 */
public interface HugeBusFixApplied {}
