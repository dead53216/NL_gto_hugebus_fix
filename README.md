# NL_gto_hugebus_fix

修 GTO 環境下「**AE2／超立方體發生器把物品推進巨型輸入總線，物品被吃掉**」。

- MC 1.20.1 / Forge，單平台，modid `gto_hugebus_fix`，log 前綴 `[hugebusfix]`。
- 不改 GTOCore、不動 gtolib；單一 mixin 掛在 gtceu。

## 現象

裝配線（或任何多方塊）用 `巨型輸入總線` 當輸入，樣板供應器經 `超立方體發生器` 推料進去：
ME 網路的料被扣掉，但總線裡沒有東西，配方也不會開始。用管道／傳送帶手動塞則完全正常。

## 根因

`巨型輸入總線` 的 `HugeBusPartMachine$HugeCustomItemStackHandler` 繼承 gtceu 的
`CustomItemStackHandler`，但**改用自己的 `stack` + `count` 兩個欄位存料**，並覆寫了
`getStackInSlot` / `insertItem` / `extractItem` / `extract` / `writeData` 等。

問題出在它**沒接管 AE2 那條插入路徑**。AE2 進 GT handler 的唯一入口是 `insertExternal`：

```
ExternalStorageFacade$ItemHandlerMEFacade.insertExternal      (appeng)
  → NotifiableItemStackHandler.insertExternal                 (gtceu)
    → CustomItemStackHandler.insertExternal                   (gtceu)
        // 迴圈呼叫虛擬方法 insert(i, key.getReadOnlyStack(), amount, sim)
      → CustomItemStackHandler.insert                         (gtceu 基底)
```

`AEItemKey.getReadOnlyStack()` 是 `new ItemStack(item, 1)`，**數量恆為 1**，真實數量在 `amount` 參數裡。
兩個 GTOCore 版本各自壞在不同地方：

| GTOCore 版本 | `insert` 覆寫 | 結果 |
|---|---|---|
| **0.5.6-beta**（目前整合包） | **沒有** | 落到 gtceu 基底 `insert`，物品寫進 `CustomItemStackHandler.stacks[]`。那個陣列巨型總線從來不讀（`getStackInSlot` 已覆寫成回傳 `this.stack`）、不顯示、**也不存檔**（`writeData` 只序列化 stack+count）。AE2 收到「已插入」把料從網路扣掉 → **物品憑空消失** |
| **GTOCore-Main**（新版原始碼） | 有 | 空倉分支只寫 `this.count = amount`，沒把數量同步回 `this.stack` → 變成 `count=N` 但 `stack` 只有 1 個。之後全量 `extractItem`／拆機 `clearInventory` 只拿得回 1 個，**少掉 N−1 個** |

管道／傳送帶走的是 `insertItem`（有正確覆寫，`count = stack.getCount()`），所以只有 AE2 路徑會中。

以上結論由反編譯實際 jar 驗證（gtocore 0.5.6-beta、jarJar 的 gtceu 26.7.3、AE2 15.267.4），非推測。

## 修法

攔截 `CustomItemStackHandler.insertExternal`，**只在對象是巨型總線 handler 時**，改用它自己正確的
`insertItem`（數量帶在 ItemStack 上，照 AE2 `ItemHandlerFacade.insertExternal` 的逐槽語意），
完全繞開兩版的 `insert`。其他任何 handler 一律原樣放行。

掛 gtceu 而非 gtocore 的理由見 `CLAUDE.md`（gtocore 是簽章 jar，掛上去會無聲失效）。

## 驗證是否生效

`logs/latest.log` 搜 `[hugebusfix]`：

1. `已載入：...` —— mod 進來了。
2. `mixin 已生效（CustomItemStackHandler.insertExternal 已攔截）。` —— 第一次有 AE2 插入任何 GT handler 時印，
   證明 mixin 真的套用到 gtceu。**沒有這行＝ mixin 沒生效**，不要繼續往下判斷。
3. `導回巨型輸入總線 insertItem：<物品> 請求 N 實收 M` —— 只印前 5 次，證明修正路徑真的接管了巨型總線。

mixin config 是 `required: true` + `defaultRequire: 1`，掛不上會當場崩並指出原因，不會靜靜地沒作用。

### 遊戲內對照測試

1. 放一個空的 `巨型輸入總線`，用樣板供應器經 `超立方體發生器` 推一種料進去。
2. 未修：ME 少料、總線是空的、拆機也拿不回來。已修：總線顯示正確數量，配方正常開始。

## 已知未修

`HugeCustomItemStackHandler.extract()` 把數量寫回 `stack` 時用到被遮蔽的區域變數（扣除前的舊值），
部分取出後 `getStackInSlot(0)` 會虛報數量。這條在 gtocore 自己的類裡，掛不上 mixin → 只能提 PR 給上游。

## 建置

根目錄跑 `.\build-jar.bat`（需 JDK 21）。產物同時進 `dist\` 與 `..\_NL_mod\1.20.1\forge\`。
