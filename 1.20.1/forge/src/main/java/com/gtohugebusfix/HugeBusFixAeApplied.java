package com.gtohugebusfix;

/**
 * 空標記介面。mixin 會把它加到 AE2 的 {@code ExternalStorageFacade} 上，
 * 自檢就能用 {@code isAssignableFrom} <b>直接斷定 mixin 到底有沒有套用</b>——
 * 不必靠「有沒有印出攔截記錄」這種會被「剛好沒觸發」混淆的間接證據。
 *
 * <p>這招在 1.0.2 立過大功：同一份 jar 裡，掛 AE2 的探針回報 {@code true}、
 * 掛 gtceu 的回報沒套用，一次就把「本 mod 設定有問題」和「GTO 那側掛不上」分開。
 */
public interface HugeBusFixAeApplied {}
