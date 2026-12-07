# 实体任务池

`entityPool<T, S>(id)` 声明一个实体任务池。 `T` 是目标实体模板，`S` 是任务状态的普通 `data` 类型。同一个实体可以登记多条独立任务。首版支持 Minecraft Java 26.2 和 26.3。

```mcfpp
import mcfpp.minecraft.entity:*

const guards = entityPool<Zombie, GuardState>("example:guards")

data Combat {
    var cooldown: int = 0
    var mode: string = "idle"
}

data GuardState {
    var combat: Combat = {}
}

@Load
func setup() {
    guards.init({ id: "minecraft:overworld" }, 0 300 0)
}

func enroll(guard: EntityRef<Zombie>) {
    var result = guards.add(guard, { combat: { cooldown: 0, mode: "idle" } })
    var handle = result.handle ?: return
    guards.withEntry(handle) { entry ->
        entry.state.combat.cooldown = 20
    }
}

@Tick
func updateGuards() {
    guards.forEach { entry ->
        if (entry.state.combat.cooldown > 0) {
            entry.state.combat.cooldown -= 1
            return
        }
        entry.withTarget { guard ->
            guard.addTag("example.ready")
        }
    }
}
```

`add` 同时接受 `EntityRef<T>` 和当前 `EntityContext`。登记结果的 `handle` 字段保存槽位 UUID，可以存入业务状态。`withEntry` 和 `remove(handle)` 直接按这个 UUID 操作槽位。槽位复用后，同一个句柄会访问新任务。`entry.remove()` 直接回收当前槽位，目标实体继续存在。

新增任务先进入暂存载体。`forEach` 开始时把暂存槽位移入活动载体，再直接遍历活动槽位。回调中新登记的任务从下一次 `forEach` 开始参与，回收的槽位立即可复用。当前轮已选中的槽位继续执行回调。每次调用都会开始一轮遍历，嵌套调用也遵循这个规则。遍历中断时，已经执行的操作保留。

`withTarget` 和 `queryTarget` 都使用目标实体作为执行者，继承调用点的空间。目标不可用时，前者返回 `false`，后者结果的 `value` 字段缺失。`queryTarget` 根据回调返回值推断结果类型。任务槽和目标回调参数均为同步借用。需要跨 tick 保存时，可保存任务句柄或复制普通状态值。

具名 `data` 内路径固定的 `int` 字段存在槽位的计分板里。缺失的可选整数没有分数。动态集合和其他值使用槽位 NBT。源码通过 `entry.state` 使用普通字段读写语法。读取整份状态产生快照，更新单个整数直接操作当前槽位的分数。

在持续加载的区块中用 `init` 创建池载体和计分项。池 ID 决定载体 UUID 和计分项名称。

完整用法见[守卫 AI 示例](../examples/stdlib/guard-ai/README.md)。
