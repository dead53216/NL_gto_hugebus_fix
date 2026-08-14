# NL mod 規則

CLAUDE.md 只放指引；實作細節寫在 `README.md`／程式碼。

- 通用規則見工作區根 `CLAUDE.md`（本檔只列 mod 專屬）。

## mod 專屬約束

- 僅 `1.20.1/forge` 單平台（GTO 整合包專用），**不抽 common**；建置用 ModDevGradle legacyforge（非 ForgeGradle）。
- modid `gto_hugebus_fix`、package `com.gtohugebusfix`、log 前綴 `[hugebusfix]`。
  簡稱用 `hugebus`（`gto` 已被 `NL_gto_craft_fix` 佔用，非唯一前綴）。
- **mixin 只准掛 `appeng.*`。** `com.gtocore.*`、`com.gtolib.*`、**`com.gregtechceu.gtceu.*` 全部掛不上。**
  gtceu 的部分是本 mod 1.0.0～1.0.2 三次實證：掛
  `com.gregtechceu.gtceu.api.transfer.item.CustomItemStackHandler`，
  `targets` 字串與 `value = X.class` 兩種寫法都試過，遊戲內標記介面自檢一律回報**沒套用**，
  且全程零錯誤零警告（連 `@Mixin target ... was not found` 都沒有）。
  1.0.2 在**同一份 jar** 內放了掛 `appeng.me.storage.ExternalStorageFacade` 的對照組探針，
  回報 `true` → 排除「本 mod mixin 設定有問題」，確定是 GTO 那側整包護住了。
  （gtocore jar 有簽章 `META-INF/GTOKEY.SF`；gtceu 雖是未簽章的 jarJar 巢狀 jar 但同樣掛不上，
  推測與 `gtonativelib` 註冊的 `gto_native` ITransformationService 有關。）
- 依賴只需 AE2。**Mixin AP 即使用 `targets` 字串也要求目標類在 compile classpath**，
  少了就 `error: Mixin target ... could not be found`（實證）——但既然 gtceu 已不能當掛點，
  就不必再列 gtceu 依賴；碰 GTOCore／gtceu 的地方一律走反射＋類名字串。
- **`@Mixin` 用 `value = X.class` 類別字面量**（Mixin AP 會警告 `is public and should be specified in value`）。
  註：1.0.2 實測顯示，掛不上 gtceu 與寫法無關，兩種寫法都不行。
- **`@Mixin` 一律用 `value = X.class` 類別字面量，禁止用 `targets = "字串"`。**
  1.0.0／1.0.1 用字串寫法，遊戲內自檢確認 mixin **完全沒套用**，且全程零錯誤零警告——
  只有 Mixin AP 出過一句 `Mixin target ... is public and should be specified in value`。
  能正常運作的 `NL_gto_craft_fix` 兩個 mixin 都是類別字面量。
  （工作區裡「掛 gtocore 會無聲失效」的舊結論，很可能也是同一個字串寫法造成的誤判。）
- mixin config 保持 `required: true` + `defaultRequire: 1`：掛不上時要**當場崩**，不要重演無聲失效。
  但注意：**目標類找不到只會 WARN 然後靜靜跳過**，`defaultRequire` 只管「已套用但注入點沒命中」，
  所以它擋不住上面那種失效——一定要留標記介面自檢。
- **診斷訊息一律用 ERROR 級別**。實證：GTO 整合包會吞掉 mod 構造子階段的 INFO——
  `NL_gto_craft_fix` 的 `[craftfix] 已載入` 在 `latest.log`／`debug.log` 都查無此行，
  而 `NL_wireless_bind_hud` 用 ERROR 全程可見。用 INFO 診斷會誤判成「mixin 沒生效」。
- 「mixin 有沒有套用」**只認標記介面**（`HugeBusFixApplied` 由 mixin `implements` 加到目標類，
  `selfCheck()` 用 `isAssignableFrom` 判定），不要靠「有沒有印出攔截記錄」——
  後者會被「這段時間剛好沒有 AE2 插入」混淆，已浪費過一輪。
- 建置與安裝：更新後把 jar 直接放進 `E:\instances\GregTech.Odyssey-0.5.6-beta\minecraft\mods\`，
  **並刪掉舊版本 jar**（同 modid 兩份會崩）。
- 修法只碰 AE2 插入路徑（`insertExternal`）。**已知未修**：`HugeCustomItemStackHandler.extract()`
  把數量寫回 `stack` 時用到被遮蔽的區域變數（扣除前的舊值），部分取出後 `getStackInSlot(0)` 會虛報。
  那條要修得掛 gtocore，已封 → 只能提 PR 給上游。
