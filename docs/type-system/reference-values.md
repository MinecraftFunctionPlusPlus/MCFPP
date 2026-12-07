# ScoreRef、NBTRef<T> 与 NBTView<S>

`ScoreRef` 和 `NBTRef<T>` 是可以保存、复制、传参和返回的显式 Minecraft 地址。`ScoreRef` 的读取值类型为 `int`；`NBTRef<T>` 的读取值类型为 `T`。

```mcfpp
import mcfpp.lang:*

const points: ScoreRef = scoreRef("#example", "points")
points.set(0)
var found = points.tryRead { value ->
    points.set(value + 1)
}

var saved: NBTRef<int> = nbtStorageRef<int>("example:data", "counter")
saved.set(10)
```

`set(value)` 按目标值类型检查赋值，返回 `void`。`tryRead { value -> ... }` 返回 `bool`，读取一次，成功后同步调用正文。存在的零值读取成功；缺失分数、实体或 NBT 路径时返回 `false`，跳过正文并清理临时结果。正文继承调用点的执行者、位置、旋转和维度。回调参数是普通值快照；修改参数不会自动写回地址。

`destination.copyFrom(source)` 在相同 `T` 的 `NBTRef<T>` 之间复制值。源实体或路径缺失时保留目标值。`address.remove()` 删除 NBT 路径，路径缺失时无效果。两者均返回 `void`。显示实体的计算属性可以用 `copyFrom` 复制类型化的值，删除原始显示 NBT 使用 `nbtEntityRef` 构造地址。

```mcfpp
var input = nbtStorageRef<IntArray>("dio:input", "entity_pool.uuid")
var thrower = nbtEntityRef<IntArray>(@s, "Thrower")
thrower.copyFrom(input)
thrower.remove()
```

## 计分板原地运算

以下方法更新引用指向的分数，并返回 `void`。右侧使用 `ScoreRef` 时，计分板直接使用该地址的分数。

| 方法 | 操作 |
| --- | --- |
| `set(int 或 ScoreRef)` | 赋值 |
| `add(int 或 ScoreRef)`、`subtract(int 或 ScoreRef)` | 加、减 |
| `multiply(int 或 ScoreRef)`、`divide(int 或 ScoreRef)` | 乘、向下取整除 |
| `modulo(int 或 ScoreRef)` | 按原版规则取模 |
| `min(int 或 ScoreRef)`、`max(int 或 ScoreRef)` | 用两者中较小或较大的分数更新目标 |
| `swap(other: ScoreRef)` | 交换两个地址的分数 |

`increase(i)` 加上 `i`，`decrease(i)` 减去 `i`，两者省略参数时都使用 `1`。例如 `decrease(3)` 减三，`decrease(-3)` 加三。除数为零时采用原版命令的失败行为。

`+=`、`-=`、`*=`、`/=`、`%=` 分别执行同样的原地运算，右侧可以是 `int` 或 `ScoreRef`。

```mcfpp
const points = scoreRef("#points", "hp")
const bonus = scoreRef("#bonus", "hp")
points += 1
points += bonus
points.min(20)
points.swap(bonus)
```

## 分数比较与算术表达式

`<`、`<=`、`>`、`>=`、`==`、`!=` 直接比较分数，结果为 `bool`。`+`、`-`、`*`、`/`、`%` 返回 `int`，两个操作数可以是 `ScoreRef` 或 `int`。表达式按从左到右的顺序读取分数，缺失的分数或实体按 `0` 求值。需要区分缺失与实际的零分时可用 `tryRead`。

```mcfpp
if (used >= capacity) {
    expandPool()
}
var available = capacity - used
```

## 创建地址

| 入口 | 地址 |
| --- | --- |
| `scoreRef(holder, objective)` | 显式固定 scoreboard holder 与 objective |
| `nbtStorageRef<T>(storageId, path)` | 命名 storage 与 NBT 路径 |
| `nbtEntityRef<T>(target, path)` | 既有 entity 目标与 NBT 路径 |
| `nbtBlockRef<T>(dimension, x, y, z, path)` | 明确维度、绝对整数坐标与 NBT 路径 |

实体、`EntityRef<E>`、上下文执行者、`Storage(id)` 和 `BlockRef` 都可以通过
`dat<S>()` 选择根视图。省略 S 时，编译器先使用唯一已知的 `NBTView<S>` 期望类型。
没有该期望类型时，实体按已知种类选 schema，storage 和方块使用 `nbt`。
`blockAt(dimension, x, y, z)` 和 `blockAt(dimension, pos3)` 创建拥有地址。
后者接受绝对位置并将各轴向下取整。使用 `ctx.block` 或 `ctx.pos.block` 可以按上下文位置借用方块地址。

实体 schema 投影也生成引用：

```mcfpp
var target = entityByName("Alice")
var health: ScoreRef = target.score["points"]
var air: NBTRef<short> = target.dat().Air
target.dat().Air = 8s
health.set(10)
```

字段和索引投影保留 schema 的实际 NBT 字段名、引号和索引语义。构造地址时，目标参数、objective、路径和动态索引从左到右求值并捕获一次；之后修改源变量不会重写已保存的地址。选择器在每次访问时按原有 entity 规则查询。列表内容移动后，引用仍访问原来的索引位置。

工厂的 `path` 是完整 Minecraft NBT 路径。例如名为 `a.b` 的单个字段需使用路径字符串 `"\"a.b\""`。有 schema 时可直接使用字段或字典索引投影，编译器负责引用键名。

## 复制与作用域

`entity.dat()` 的类型为 `NBTView<S>`。目标版本的标准库声明决定 S 的字段。字段名区分大小写，例如 `Air`、`UUID` 和 `Motion`。已知僵尸的视图还提供 `Health`。视图只提供地址投影，读取和写入使用字段或显式路径产生的引用。

```mcfpp
data CounterState {
    var count: int
    var `a.b`: int
}

func update(state: NBTRef<CounterState>, path: string) {
    var view = state.view<CounterState>()
    view.count = 3
    var oneKey = view.`a.b`
    oneKey.set(4)
    view.path<int>(path).set(5)
}
```

对已保存的引用仍可投影字段、列表和数组下标、常量字典键。`path<T>(p)` 将完整的 Minecraft 路径接在当前地址之后，动态路径在调用时捕获。`view<S>()` 保留当前节点并选择字段布局。局部 schema 已声明的重叠字段必须保留原类型和写入权限。两种地址类型的类型实参均不变。对复合字段执行 `set` 会替换整个节点，直接给子字段赋值则保留其兄弟字段。

`dat<nbt>()` 和 `view<nbt>()` 选择原始视图，清除当前 schema 约束。
可以使用 `path<T>()` 访问标签，也可以再次用 `view<S>()` 选择布局。地址及借用作用域随视图保留。

引用赋值复制地址描述。`var copy = saved` 后，两个引用访问同一地址；`saved = other` 只更换 `saved` 的地址。`const` 限制引用的重赋，仍可使用 `set` 写入目标。`ScoreRef` 与 `NBTRef<int>` 类型独立；可写的 `NBTRef<T>` 对 `T` 不变。

`NBTRef<T>` 要求 `T` 具有运行期存储布局。外部 NBT 符合该布局由调用方保证；`tryRead` 报告命令读取是否成功，不递归检查外部载荷的全部类型结构。

实体读取沿用现有单目标要求；多目标写入沿用 entity 消费者的写入规则。由 `ctx.executor` 派生的引用携带同步借用作用域，允许在活跃作用域内传递和使用；包装、擦除或嵌套存储不能使其逃出作用域。

公开的 `ref expression` 调用语法已移除。原先对普通局部变量取引用的代码应改为显式 Minecraft 地址，并通过 `set` / `tryRead` 访问。

可编译项目见[显式地址引用示例](../../examples/references/README.md)。
