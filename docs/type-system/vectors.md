# 向量

`ivecN` 和 `fvecN` 分别表示由 `N` 个 `int` 或 `float` 组成的向量，`N` 是正整数。`vecN` 是 `ivecN` 的别名，沿用现有整数向量的库签名。两个类型都以 NBT 列表存储。

```mcfpp
var displacement = ivec3(1, -2, 3)
var velocity = fvec3(0.25, 0, -1.5)
velocity = velocity * 2
velocity[1] = 0.5
var speed = velocity.length()
```

从 Minecraft 26.3 起，可以用分量构造向量，使用常量或运行时 `int` 下标读写分量。下标从零开始，原版 NBT 的负下标从列表末尾计数。运行时越界由原版 NBT 命令处理。`values as fvec3` 产生共享原列表位置的临时视图，要求列表具有对应的长度和分量类型。普通赋值、声明初始化、传参和返回都复制向量载荷。

同类型、同维度的向量支持加减和数值相等比较。向量也支持取负、在任一侧乘以标量，以及除以标量。整数向量使用整数标量，浮点向量也接受整数标量。`length()` 返回欧氏长度，类型为 `float`。

计算通过 Minecraft 的 `compute` 写入新的 NBT 列表。整数除法向下取整。结果分量以零初始化，原版计算失败的分量保留零。

26.3 的数据包由语言中的向量操作提供浮点向量计算。依赖旧版 `math.3vec_float` 函数的代码可以迁移到 `fvecN`。目标低于 26.3 时仍可使用原有的 `vecN` 和旧向量数据包函数。
