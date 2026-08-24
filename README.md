# NL_gto_hugebus_fix

修 GTO 環境下「**AE2／超立方體發生器把物品推進巨型輸入總線，物品被吃掉**」。

- MC 1.20.1 / Forge，單平台，modid `gto_hugebus_fix`，log 前綴 `[hugebusfix]`。
- 不改 GTOCore、不動 gtolib；單一 mixin 掛在 gtceu。

> ## ⚠ 相容性警告：只適用 GTOCore 0.5.6-beta
>
> 本 mod 的修法是把 AE2 的插入導去 `IItemHandler.insertItem`。
> **這條路只有在存料 handler 自己覆寫了 `insertItem` 時才正確。**
>
> | GTOCore | 覆寫 `insert` | 覆寫 `insertItem` | 本 mod |
> |---|---|---|---|
> | 0.5.6-beta | ✗ | **✓** | 修復有效 |
> | 較新版（GTOCore-Main） | ✓ | **✗** | **⚠ 會吃掉物品，請勿使用** |
>
> 較新版的 `HugeCustomItemStackHandler` 沒有覆寫 `insertItem`，本 mod 的插入會落到
> gtceu 基底 `CustomItemStackHandler.insertItem`。那裡有兩個致命性質：
>
> 1. `getStackLimit = min(getSlotLimit, stack.getMaxStackSize())` → 巨型總線被壓成 **64** 上限。
> 2. 結尾的 `this.onContentsChanged(slot)` 是**虛擬呼叫**，較新版把它覆寫成
>    `count = stacks[0].getCount()` → 權威數量被 `stacks[0]` 覆寫。
>
> 而較新版自己的 `insert()` 在空倉分支寫 `stacks[0] = stack.copy()`（數量恆為 1）、
> `this.count = amount`。兩者一疊：只要本 mod 插入一次，`count` 就從 N 崩成 ≤64，
> **差額直接消失**。這比不裝本 mod 還糟（不裝只會退回上游「少掉 N−1 個」）。
>
> **1.1.0 只加診斷、未修此問題**（見「已知未修」）。進世界時 `自檢 2/4` 會直接判定並警告。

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

## Bug 3：分倉把整批料推到用不到的倉（1.4.0 修）

分倉的「一批」原本定義成「**一個 server tick**」。**那是錯的**——AE2 一個 tick 可以連推好幾次樣板。

實測 log（16 個巨型總線、配方 8 種材料），`14:24:44.763~.764` 這 **1 毫秒**內推了 4 次：

| 推送 | 落點 | 遮罩 | 結果 |
|---|---|---|---|
| 第 1 次 | #0–#7 | 累積到 `11111111` | ✓ |
| 第 2 次 | **#8–#15** | 累積到 `1111111111111111` | ✗ 配方讀不到，料卡死 |
| 第 3 次 | #0–#7 | 16 位全滿，跳過失效 | ✓ 反而正確 |
| 第 4 次 | #0–#7 | 同上 | ✓ |

第 2 次推送時遮罩還留著第 1 次的，8 種材料全被「這倉本批用過了」擋掉，只好落到 #8–#15。
玩家看到的是「ME 扣了 4 份料、機器只跑得動 3 份」，很像 Bug 1 的被吃掉，但**東西沒有消失，是卡在配方讀不到的倉**。

諷刺的是，分倉只在它「還有效」的時候出錯：遮罩一旦塞滿，跳過變成 no-op，
不設限那一輪反而靠物品身分（含 NBT）自己找到對的倉。

**觸發條件**：配方用模具把同種材料其中一份改名以免堆疊。改名讓兩份變成不同的 `AEItemKey`，
配方因此每次推送 N 筆獨立插入，倉數 ÷ N 就決定了第幾次推送會被擠走。

**修法**：改用「**收到的物品等於本批第一個物品**」當新一批的訊號——那正是樣板重頭推的樣子。
比對用 `AEItemKey.equals`（含 NBT），**不能只比 item id**：改名前後 id 相同、只有 NBT 不同。

> 已知限制：若配方第一格材料在同一次推送中又出現一次，會誤判成新批次。
> 結果是那份料併回第一個倉、對應的倉空著——與修正前同一種失敗，不會更糟。

## 修法

在 AE2 的 `ExternalStorageFacade` 用 `@Redirect` 換掉 `insert(...)` 內呼叫 `insertExternal` 的那一下：
**只在底下是巨型總線時**改用標準 `IItemHandler.insertItem` 逐槽插入（巨型總線對這條有正確覆寫），
完全繞開兩版的 `insert`。其他容器一律原路放行 → 新舊 GTOCore 都吃得到。

分倉規則（Bug 2）：**同一批推送內，已經收過料的巨型總線會被跳過**（「一批」怎麼認見 Bug 3），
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

### 診斷全部集中在 `logs/hugebusfix.log`（1.3.0 起）

`latest.log` 只留一行指路：`v1.4.0 診斷全部寫在 …（latest.log 不再重複）`。
**回報問題請附 `logs/hugebusfix.log`**。

- 每次啟動遊戲覆寫，前一次保留成 `hugebusfix.log.old`；超過 32 MB 也會換檔。
- 逐行 flush，遊戲當掉或直接關視窗都不會掉最後幾行。
- **不設任何印量上限。** 檔案獨立又有輪替，沒有「別洗爆共用 log」的顧慮。
  1.1.0／1.2.x 的上限（導回 5 筆、警告各 20 筆）在實測中反而是致命傷：
  一次樣板推送就把 5 筆用光，之後整場遊戲的插入一律查不到。
- 實作刻意**不用** log4j 的程式化 appender（要碰 log4j-core 內部 API，在 Forge 的 module
  環境下是額外的失敗點），自己開 `BufferedWriter`；**只有寫檔失敗時**才退回 log4j，
  免得診斷整個消失。

1.2.x 曾把「重要的行」同時寫兩邊，結果是同一件事要維護兩套判斷，
而看 `latest.log` 的人拿到的永遠是殘缺版本。一個檔案就沒有這個問題。

### hugebusfix.log 應該有的行

搜 `[hugebusfix]`，**進世界後**應該有五行：

1. `已載入 v1.4.0：...` —— mod 進來了。
2. `自檢 1/4：mixin 已套用到 appeng.me.storage.ExternalStorageFacade ✓ 修復生效中。`
   —— **直接斷定**，不靠「有沒有攔截記錄」這種會被「剛好沒觸發」混淆的間接證據：
   mixin 會把空標記介面 `HugeBusFixAeApplied` 加到目標類上，自檢用 `isAssignableFrom` 檢查。
   印 `✗` 就是沒套用，別再往下判斷。
3. **`自檢 2/4：handler 覆寫 insert=?、insertItem=?`** —— **最關鍵的一行。**
   `insertItem=true` 是 0.5.6-beta，修復有效；`insertItem=false` 是較新版，
   本 mod 會吃掉物品並印出明確警告（見開頭的相容性警告）。
4. `自檢 3/4：gtocore=…、gtceu=…、ae2=…、本 mod=v…` —— 環境版本，回報必附。
5. `自檢 4/4：<handler> 覆寫方法=[…]` —— handler 實際覆寫的方法表，
   變體判定的原始依據；GTOCore 改版時靠這行就能認出新形狀。

之後每種**容器形狀**第一次遇到時記一行（同形狀只記一次）。放行分兩級：

- **子 handler 類名帶 `Huge` 卻對不上內建字串** → `⚠ 疑似巨型輸入總線但認不出來`。
  這代表 GTOCore 改過類名，修復對你沒生效，要回報。
- **一般機器**（`NotifiableItemStackHandler`）、**流體 facade**（`FluidHandlerFacade`）
  → 記成「正常放行」，因為不介入本來就是對的。

  > `HugeNotifiableItemStackHandler extends NotifiableItemStackHandler`，差別在建構時塞的 `storage`：
  > 前者 1 格 + `HugeCustomItemStackHandler`（`long count`、`getSlotLimit`=MAX_VALUE），
  > 後者 N 格 + 普通 `CustomItemStackHandler`（每槽 64）。看到後者就是普通總線，不該介入。
  >
  > 1.1.0 對所有放行都喊「請回報這行」，等於把正常機器標成災情——1.2.0 修掉。

真的推料進去時，**每一筆**都記（不再有 5 筆上限）：
`導回 #N：<物品> 請求 N 實收 M（倉遮罩 …）｜各倉庫存 #p A->B(宣稱+C)`。遮罩就是分倉狀態：同批第二份相同材料會看到遮罩非 0，
代表前一個倉被跳過了。`各倉庫存` 是讀回驗證的原始數據，可以直接追某個物品的數量變化。

### 讀回驗證（1.1.0 起）

`請求 N 實收 M` 的 `M` **完全取自 `insertItem` 的回傳值**，而本 mod 要修的 bug 類別正是
「handler 回報成功但東西沒真的存進去」——等於拿嫌疑犯自己的證詞當證據。
實測一份 log 裡 301 行「認出」加 5 行「請求 N 實收 N」全部正常，物品照樣消失。

所以 1.1.0 在每次真實插入的前後，各讀一次總線的**權威數量**（存料 handler 的 `long count` 欄位，
反射取得，兩個變體都有），跟 `insertItem` 宣稱收下的量逐個子 handler 對帳：

- **認出總線的當下就先探一次**：
  `讀回驗證：可用 ✓ N 個巨型總線的權威 count 都讀得到` 或 `⚠ 讀回驗證：不可用！…`。
  **沒有這行就不要用「沒有警告」去推論「插入沒問題」。** 讀回驗證只在對不上時出聲，
  所以「沒警告」有兩種相反的意思：真的沒事，或**它根本沒跑**（讀不到 `storage`／`count`
  欄位時 `storedOf` 回 −1，`verify` 直接跳過，一聲不吭）。1.2.0 少了這個正面訊號，
  導致拿「0 筆不符」去推論「不是插入路徑丟的」——那是無效推論。
- 對不上 → `⚠ 讀回驗證不符：… 宣稱收下 X，但該倉權威庫存 A → B（實際變化 C，差 D）`。
  **差值為負就是物品被吃掉了。**
- `count` 與 `getStackInSlot(0)` 不一致 → `⚠ 倉內帳目脫同步：…`。
  這是「下一次插入會爆掉」的前兆，因為基底 `insertItem` 結尾的 `onContentsChanged`
  在較新版會做 `count = stacks[0].getCount()`。

純觀測，不改變任何插入行為。所有計數與限流**每次進世界歸零**（1.0.4 是整個 JVM 只印一輪，
第二次進世界後完全靜音）。

**讀回驗證涵蓋不到的地方**（這些位置掉東西，它一句話都不會說）：

- **被放行的容器**——只驗認出來的巨型總線，`原樣放行` 的一律沒驗。
- **取出側**——只掛 AE2 的插入路徑，機器消耗與 `extractItem` 都沒有觀測點；
  已知未修的 `extract()` 虛報就在這一側。
- **沒走 `ExternalStorageFacade` 的路徑**——例如樣板供應器直接推鄰接容器。

> 測試前把那個巨型輸入總線**敲掉重放**（或重載世界），先把已經堵死的幽靈槽清乾淨，
> 否則修好了也會被舊狀態擋住。

mixin config 是 `required: true` + `defaultRequire: 1`，掛不上會當場崩並指出原因，不會靜靜地沒作用。

### 遊戲內對照測試

1. 放一個空的 `巨型輸入總線`，用樣板供應器經 `超立方體發生器` 推一種料進去。
2. 未修：ME 少料、總線是空的、拆機也拿不回來。已修：總線顯示正確數量，配方正常開始。

## 已知未修

**1. 較新版 GTOCore 上本 mod 會吃掉物品。** 見開頭的相容性警告。1.1.0 只做到「偵測並警告」
（`自檢 2/4`），沒有改插入行為。要修的話得依實際覆寫情況分支：較新版改走它正確覆寫的
`insert(slot, stack, amount, simulate)`，並回寫 `stacks[0]` 修復脫同步；認不出的變體一律原樣放行。
本機只有 0.5.6-beta 實例，該分支**無法遊戲內實測**，所以先不動。

**2. `HugeCustomItemStackHandler.extract()` 虛報數量。** 把數量寫回 `stack` 時用到被遮蔽的區域變數
（扣除前的舊值），部分取出後 `getStackInSlot(0)` 會虛報。這條在 gtocore 自己的類裡，
掛不上 mixin → 只能提 PR 給上游。1.1.0 的「倉內帳目脫同步」診斷會抓到它造成的落差。

## 上游回報

給 GTO 整合包 repo 的 issue 草稿見 [ISSUE-upstream.md](ISSUE-upstream.md)（照 `1-report-bug.yml` 模板欄位擬，簡體中文）。

## 建置

根目錄跑 `.\build-jar.bat`（需 JDK 21）。產物同時進 `dist\` 與 `..\_NL_mod\1.20.1\forge\`。
