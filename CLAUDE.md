# NL mod 規則

CLAUDE.md 只放指引；實作細節寫在 `README.md`／程式碼。

- 通用規則見工作區根 `CLAUDE.md`（本檔只列 mod 專屬）。

## mod 專屬約束

- 僅 `1.20.1/forge` 單平台（GTO 整合包專用），**不抽 common**；建置用 ModDevGradle legacyforge（非 ForgeGradle）。
- modid `gto_hugebus_fix`、package `com.gtohugebusfix`、log 前綴 `[hugebusfix]`。
  簡稱用 `hugebus`（`gto` 已被 `NL_gto_craft_fix` 佔用，非唯一前綴）。
- mixin **只准**掛 `com.gregtechceu.gtceu.*` 與 `appeng.*`；**禁止**掛 `com.gtocore.*` / `com.gtolib.*`。
  gtocore jar 有簽章（`META-INF/GTOKEY.SF`）且 `com/gtocore/mixin` 標 `Sealed: true`，
  同工作區 `NL_gto_craft_fix` 已兩度實證掛上去會**無聲失效**（jar 內有類、config 正常載入、零錯誤，但注入沒套用）。
  gtceu 是 gtocore 內 jarJar 的巢狀 jar，**未簽章未 sealed**，可正常掛。
- 依賴：AE2（`insertExternal` 簽章需要 `AEItemKey` / `Actionable`）＋ gtceu `modCompileOnly`。
  **Mixin AP 即使用 `targets` 字串也要求目標類在 compile classpath**，少了就
  `error: Mixin target ... could not be found`（實證）。gtceu 加 `transitive = false`，
  否則會把 ldlib/architectury 整串拖進來；版本對齊整合包內 jarJar 的那份（0.5.6-beta → 26.7.3）。
  程式碼本身不呼叫任何 gtceu 型別，一律轉型成 Forge `IItemHandler`，所以 gtceu 只需編譯期存在。
- mixin config 保持 `required: true` + `defaultRequire: 1`：掛不上時要**當場崩**，不要重演無聲失效。
- 修法只碰 AE2 插入路徑（`insertExternal`）。**已知未修**：`HugeCustomItemStackHandler.extract()`
  把數量寫回 `stack` 時用到被遮蔽的區域變數（扣除前的舊值），部分取出後 `getStackInSlot(0)` 會虛報。
  那條要修得掛 gtocore，已封 → 只能提 PR 給上游。
