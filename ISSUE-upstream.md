# GTO Issue 草稿（Bug Report / 错误报告）

提交網址：https://github.com/GregTech-Odyssey/GregTech-Odyssey/issues/new?template=1-report-bug.yml

---

## 標題 / Title

```
巨型输入总线：经 AE2／超立方体发生器推送的物品被吞掉，之后完全停止推料
```

---

## GTO Pack Version / GTO 包版本

```
0.5.6-beta（gtocore-forge-1.20.1-0.5.6-beta.jar）
```

> 若啟動器顯示帶 commit 短碼的版本（如 `0.5.6-beta-266d67`），請改填完整那串。

---

## Priority / 优先级

```
Major / 重要
```

> 理由：物品直接消失屬不可逆資源損失，且會使該條自動化永久堵死。

---

## Play Environment / 游戏环境

```
Single Player / 单人游戏
```

---

## Expected Behavior / 预期行为

```
用 AE2 样板供应器经超立方体发生器把材料推入装配线的巨型输入总线时：

1. 材料应正确进入总线，并能被配方消耗。
2. 配方中有两格相同材料时，应按配方顺序分别进入两个总线（装配线要求第 i 格材料进第 i 个输入仓）。
```

---

## Observed Behavior / 实际行为

```
1. 物品从 ME 网络被扣除，但总线里没有东西、UI 显示为空，拆机也拿不回来 —— 物品彻底消失。
2. 每次进入世界大约被吞掉 64 个之后，总线就完全不再接受推送（AE2 判定没有空间），
   自动化永久堵死；重载世界后又重复「吞 64 个 → 堵死」。
3. 用管道／传送带手动塞则完全正常，只有 AE2 路径会中招。

## 根因

已通过反编译 gtocore-forge-1.20.1-0.5.6-beta.jar、其内 jarJar 的 gtceu 26.7.3、AE2 15.267.4 验证，
并在游戏内用 mixin 自检确认「该 handler 确实没有覆写 insert(int,ItemStack,int,boolean)」。

`HugeBusPartMachine$HugeCustomItemStackHandler` 继承 gtceu 的 `CustomItemStackHandler`，
但改用自己的 `stack` + `count` 两个字段存料，并覆写了 `getStackInSlot` / `insertItem` /
`extractItem` / `extract` / `writeData` / `readData`。

问题是它没有接管 AE2 的插入路径：

    ExternalStorageFacade$ItemHandlerMEFacade.insertExternal      (AE2)
      → NotifiableItemStackHandler.insertExternal                 (gtceu)
        → CustomItemStackHandler.insertExternal                   (gtceu)
            // 循环调用虚方法 insert(i, key.getReadOnlyStack(), amount, sim)
          → CustomItemStackHandler.insert                         (gtceu 基类)

0.5.6-beta 的 `HugeCustomItemStackHandler` **没有覆写 `insert(int, ItemStack, int, boolean)`**，
于是落到基类实现，物品被写进基类的 `stacks[]` 数组。而这个数组巨型总线从不读取
（`getStackInSlot` 已覆写为返回 `this.stack`）、UI 不显示、`writeData` 也只序列化
`stack` + `count`（不存档）。AE2 却收到「已插入」的回报并把料从网络扣除 → 物品凭空消失。

二段恶化：基类 `insert` 的上限是
`min(getSlotLimit(0) = Integer.MAX_VALUE, stack.getMaxStackSize() = 64)`，
幽灵槽被填到 64 之后一律返回 0，AE2 判定「没有空间」而完全停止推料。
该数组不存档，所以重载世界会清空，于是循环。

管道／传送带走的是 `insertItem`（有正确覆写，`count = stack.getCount()`），所以不受影响。

## 主线源码同样有问题（变体不同）

当前 GTOCore 主线已补上 `insert` 覆写，但空仓分支只写 `this.count = amount`，
没有把数量同步回 `this.stack`；而传入的 `AEItemKey.getReadOnlyStack()` 数量恒为 1
（`new ItemStack(item, 1)`），于是变成 `count = N` 但 `stack` 只有 1 个。
之后 `extractItem` 全量取出（`amount >= count` 分支直接返回 `this.stack`）
或拆机 `clearInventory`，都只能拿回 1 个，仍然少掉 N-1 个。

顺带两处同类问题：

- `extract(int, int, boolean)` 里 `var count = MathUtil.saturatedCast(this.count);` 遮蔽了字段，
  随后 `stack.setCount(MathUtil.saturatedCast(count))` 写回的是扣除前的旧值
  → 部分取出后 `getStackInSlot(0)` 会虚报数量。
- `extractItem(int, int, boolean)` 的 `simulate` 分支直接 `return stack;`（内部活体 ItemStack），
  调用方一旦 `setCount`／`shrink` 就会污染仓内状态。

## 附带问题：同种材料无法分仓

装配线要求「配方第 i 格材料进第 i 个输入仓」。AE2 的
`AEProcessingPattern.pushInputsToExternalInventory` 在
`sparseInputs.length != inputs.length`（配方有重复材料格）时会逐格调用 `pushInput`，
也就是两次独立插入。但巨型总线容量无上限，两次都被同一个总线吃光，
第二个总线永远是空的，配方无法成立。

注意这一条在上面的吞物品问题修好之前，会被「基类 insert 上限 64」意外遮住，修完才会浮现。
```

---

## Suggested Resolution / 建议解决方案

```
一句话：巨型输入总线没有接管 AE2 走的 insert(...) 路径，物品落进基类那个既不读取也不存档的
stacks[] 数组；另外它容量无上限，导致配方里两格相同材料会被同一个总线一并吃下。

以下都在 HugeBusPartMachine.java 的内部类 HugeCustomItemStackHandler 里。


================================================================
问题 1：物品被吞掉 —— 覆写 insert(int, ItemStack, int, boolean)
================================================================

这个类改用自己的 stack + count 两个字段存料，覆写了 getStackInSlot / insertItem /
extractItem / extract / writeData / readData，唯独漏了 AE2 会走的
insert(int slot, ItemStack stack, int amount, boolean simulate)。
两个版本各自坏在不同地方：

--- 0.5.6-beta：完全没有覆写，落到 gtceu 基类 ---

基类 CustomItemStackHandler.insert 的实现大意是：

    ItemStack existing = this.stacks[slot];                       // 幽灵数组
    int limit = getStackLimit(slot, stack) - existing.getCount();  // min(getSlotLimit(0), 64)
    if (limit < 1) return 0;
    if (!simulate) {
        if (existing.isEmpty()) this.stacks[slot] = stack.copyWithCount(...);
        else existing.grow(...);
    }
    return ...;

两个后果：

  (1) 物品写进 this.stacks[]。但巨型总线的 getStackInSlot 已被覆写为返回 this.stack，
      UI 不读这个数组，writeData 也只序列化 stack + count（不存档）
      → AE2 收到「已插入」并从网络扣料，物品彻底消失。

  (2) getSlotLimit(0) 被覆写为 Integer.MAX_VALUE，但 getStackLimit 会再和
      stack.getMaxStackSize()（64）取 min。幽灵槽填到 64 之后 limit 恒为 0，
      insert 一律返回 0 → AE2 判定「没有空间」，该总线彻底停止收料。
      数组不存档，重载世界后清空，于是循环「吞 64 个 → 堵死」。

--- 主线：覆写了，但空仓分支漏了一行 ---

现状：

    if (count < 1 || this.stack.isEmpty()) {
        if (!simulate) {
            this.stack = stack.copy();
            this.count = amount;
            onContentsChanged(0);
        }
        return amount;
    }

数量是由 amount 参数传入的，而传进来的 ItemStack 是 AEItemKey.getReadOnlyStack()，
它是 new ItemStack(item, 1)，数量恒为 1。于是变成 count = N 但 this.stack 只有 1 个。
后果：

  - extractItem 的 amount >= count 分支直接 return this.stack，只拿得回 1 个，
    count 却已被清零 → 少掉 N-1 个；
  - 拆机 clearInventory 掉落的也是 this.stack，同样只有 1 个。

对照同一个类的 insertItem：那条路径因为数量本来就带在 ItemStack 上，
写的是 count = stack.getCount()，所以管道／传送带插入完全正常 —— 只有 AE2 路径中招。

改法（补最后一行）：

    this.stack = stack.copy();
    this.count = amount;
    this.stack.setCount(MathUtil.saturatedCast(this.count));   // 主线目前缺这一行


================================================================
问题 1 附带：同一个类里另外两处同类的 stack / count 不同步
================================================================

  (a) extract(int slot, int amount, boolean simulate)

      开头 var count = MathUtil.saturatedCast(this.count); 用局部变量遮蔽了字段，
      部分取出分支里：

          this.count -= amount;
          stack.setCount(MathUtil.saturatedCast(count));   // count 是扣除前的旧值

      写回的是旧值 → 取出后 getStackInSlot(0) 虚报数量。应改用 this.count。
      （方向和问题 1 相反：一个少报、一个多报。）

  (b) extractItem(int slot, int amount, boolean simulate)

      simulate 分支 return stack; 直接把内部活体 ItemStack 交给调用方，
      对方一旦 setCount / shrink 就会污染仓内状态。应返回 copy()。


================================================================
问题 2：同种材料不分仓 —— 请勿用「限制容量」来解
================================================================

装配线要求「配方第 i 格材料进第 i 个输入仓」。而 AE2 的
AEProcessingPattern.pushInputsToExternalInventory 在 sparseInputs.length != inputs.length
（配方有重复材料格）时，会逐个 sparse 格调用 pushInput，也就是两次独立的 insert。
巨型总线容量无上限，两次都被同一个总线吃光，第二个总线永远是空的 → 配方不成立。

注意：这一条在问题 1 修好之前，会被基类那个「64 上限」意外遮住，修完才会浮现。

**不建议给巨型输入总线加容量上限。** 它容量高正是为了让装配线能连续／并行跑多批，
限制容量会破坏这个设计意图。建议改在「推送分配」这一层做：
同一次样板推送内，一个巨型总线只接收一格 sparse 材料，第二格相同材料落到下一个总线。

两条需要覆盖的路径：

  (a) 有向超立方体发生器：DirectedTesseractMachine.pushPattern 本来就是
      sparseInputs[i] → targets[i] 的精确映射，在这一层最容易做对。

  (b) 经多方块合并 handler 推送：AE2 拿到的是整个多方块的 ItemHandlerList
      （已确认它按 handlers[] 数组顺序累加 slot），逐槽插入时第一个巨型总线会把
      两格材料一并吃下。这条路径同样需要「一次推送、一个总线只收一格」的分配规则。

补充：在第三方 mod 里于 AE2 层（ExternalStorageFacade）只能用「同一 server tick 内
一个总线不重复收料」来近似，因为那一层看不到样板推送的边界；
上游在 pushPattern 里知道真正的边界，可以做得精确。
```

---

## Related Mod (Optional) / 相关模组（可选）

- [x] **GTOCore**
- [ ] AE2
- [ ] GTM

---

## Final Checklist / 最终检查清单（三項都要勾，送出前自行確認）

- [ ] 我已搜索问题跟踪器，确认不存在类似报告。
- [ ] 我可以通过遵循上述步骤持续重现此问题，或无需重现。
- [ ] 我理解因整合包飞速地更新，非最新版本或极其相近的版本的错误极大可能已经修复。
