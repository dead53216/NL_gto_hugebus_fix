package com.gtohugebusfix;

/**
 * 對照組標記介面，加在 AE2 的 {@code ExternalStorageFacade} 上（純探針，不改任何行為）。
 *
 * <p>用途：把「mixin 掛不上」的兩種可能一次分開——
 * <ul>
 *   <li>AE2 ✓ 而 gtceu ✗ → 問題是 gtceu／GTO 那邊特有（類被保護或載入時機太早），修法要搬到 AE2 層。</li>
 *   <li>兩個都 ✗ → 是本 mod 的 mixin 設定本身有問題（寫法／refmap／建置）。</li>
 * </ul>
 */
public interface HugeBusFixAeApplied {}
