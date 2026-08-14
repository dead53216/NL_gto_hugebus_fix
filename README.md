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

而且會**二段惡化**：基底 `insert` 的上限是 `min(getSlotLimit(0)=Integer.MAX_VALUE, maxStackSize=64)`，
幽靈槽被填到 64 之後一律回 0 → AE2 認為「沒空間」而**完全停止推料**。那個陣列不存檔，
所以重載世界會清空，於是「再吃掉 64 個 → 再堵死」循環。**先吃掉、後不發送，是同一個 bug 的兩段。**

## Bug 2：同種材料沒有分倉

裝配線要求「配方第 i 格材料進第 i 個輸入倉」。配方有**兩格相同材料**時，AE2 會分兩次插入
（`AEProcessingPattern.pushInputsToExternalInventory`：`sparseInputs.length != inputs.length`
時改成逐格 `pushInput`），但巨型總線容量無上限，兩次都被同一個倉吃光 → 第二個倉永遠空著，配方不成立。

修 Bug 1 之前，這問題被「基底 `insert` 上限 64」意外遮住了。

## 修法

在 AE2 的 `ExternalStorageFacade` 用 `@Redirect` 換掉 `insert(...)` 內呼叫 `insertExternal` 的那一下：
**只在底下是巨型總線時**改用標準 `IItemHandler.insertItem` 逐槽插入（巨型總線對這條有正確覆寫），
完全繞開兩版的 `insert`。其他容器一律原路放行 → 新舊 GTOCore 都吃得到。

分倉規則（Bug 2）：**同一個 server tick 內（＝同一次樣板推送），已經收過料的巨型總線會被跳過**，
逼第二份相同材料落到下一個倉。跳過後若還有剩，再**不設限跑一次補完**——
確保收到的量絕不會比不分倉時少，不會製造新的吞物品。

- 用 `@Redirect` 而非 `@Inject(HEAD)+cancel`：後者會跳過 `insert` 尾端的 `changeListener.run()`，
  AE2 靠它通知網路內容變動。
- 判定結果用 `@Unique` 欄位**快取在 facade 實例上**（`insert` 是熱路徑，反射只做一次）。
- 也認得 `ItemHandlerList`（多方塊把多個 part 併起來的情況）：整包導回，
  `ItemHandlerList.insertItem` 會自己路由到正確的子 handler。

### 為什麼掛 AE2 而不是 gtceu／gtocore

1.0.0～1.0.2 三次實證：掛 gtceu 的 `CustomItemStackHandler`，`targets` 字串與 `value = X.class`
兩種寫法都試過，遊戲內自檢一律回報**沒套用**，且全程零錯誤零警告。1.0.2 在同一份 jar 內放了
掛 `appeng.me.storage.ExternalStorageFacade` 的對照組探針，回報 `true` → 排除本 mod 設定問題，
確定是 GTO 那側（gtocore／gtolib／gtceu）整包護住了。詳見 `CLAUDE.md`。

## 驗證是否生效

**所有診斷訊息一律用 ERROR 級別印。** GTO 整合包的 log 設定會吞掉 mod 構造子階段的 INFO——
同工作區 `NL_gto_craft_fix` 的 `[craftfix] 已載入` 就從沒出現在 `latest.log`／`debug.log` 裡，
而 `NL_wireless_bind_hud` 用 ERROR 全程可見。看不到的診斷訊息等於沒有。

`logs/latest.log` 搜 `[hugebusfix]`，**進世界後**應該有三行：

1. `已載入 v1.0.4：...` —— mod 進來了。
2. `自檢 1/2：mixin 已套用到 appeng.me.storage.ExternalStorageFacade ✓ 修復生效中。`
   —— **直接斷定**，不靠「有沒有攔截記錄」這種會被「剛好沒觸發」混淆的間接證據：
   mixin 會把空標記介面 `HugeBusFixAeApplied` 加到目標類上，自檢用 `isAssignableFrom` 檢查。
   印 `✗` 就是沒套用，別再往下判斷。
3. `自檢 2/2：巨型輸入總線 handler 覆寫 insert(...) = true/false（變體說明）`
   —— 回報這份 GTOCore 屬於哪個 bug 變體，順便確認 GTOCore 的類真的載得到。

之後第一次認出時會印 `認出巨型輸入總線：N 個子 handler，其中 K 個是巨型總線`，
真的推料進去時再印 `導回巨型輸入總線 insertItem：<物品> 請求 N 實收 M（本批已用倉遮罩 ...）`（只印前 5 次）。
遮罩就是分倉狀態：同批第二份相同材料會看到遮罩非 0，代表前一個倉被跳過了。

> 測試前把那個巨型輸入總線**敲掉重放**（或重載世界），先把已經堵死的幽靈槽清乾淨，
> 否則修好了也會被舊狀態擋住。

mixin config 是 `required: true` + `defaultRequire: 1`，掛不上會當場崩並指出原因，不會靜靜地沒作用。

### 遊戲內對照測試

1. 放一個空的 `巨型輸入總線`，用樣板供應器經 `超立方體發生器` 推一種料進去。
2. 未修：ME 少料、總線是空的、拆機也拿不回來。已修：總線顯示正確數量，配方正常開始。

## 已知未修

`HugeCustomItemStackHandler.extract()` 把數量寫回 `stack` 時用到被遮蔽的區域變數（扣除前的舊值），
部分取出後 `getStackInSlot(0)` 會虛報數量。這條在 gtocore 自己的類裡，掛不上 mixin → 只能提 PR 給上游。

## 上游回報

給 GTO 整合包 repo 的 issue 草稿見 [ISSUE-upstream.md](ISSUE-upstream.md)（照 `1-report-bug.yml` 模板欄位擬，簡體中文）。

## 建置

根目錄跑 `.\build-jar.bat`（需 JDK 21）。產物同時進 `dist\` 與 `..\_NL_mod\1.20.1\forge\`。
