# MCFPP 技术报告：一个函数如何成为 Minecraft 数据包

**分析基线**　2026 年 11 月 29 日，`kotlin-latest` 工作区，基线提交 `8fb46151`。仓库的发行说明使用预览版名称 **26m11a**，CLI 版本为 **0.1.0**。`mcfpp.toml` 中的 `version` 指 Minecraft 目标版本。三者分别标识发行批次、编译器和游戏环境。[发行说明](../RELEASE-NOTES.md)

MCFPP 让数据包作者用函数、类型、集合和实体引用描述玩法。编译器把这些结构翻译成原版函数、记分板操作、NBT 读写和资源文件。编译器运行在 JVM 上。游戏加载生成的数据包后执行 Minecraft 命令。理解这两段执行时间，是判断一个值能否成为常量、一段回调何时运行、一个扩展需要安装在哪里的起点。

本文面向能读简单程序、希望理解编译器或维护数据包的读者。第 1 节先展示一份实物。第 2 至 5 节解释程序的含义，第 6 至 8 节追踪命令的生成，第 9 至 12 节解释游戏接口、扩展、分发和工具。文中标明“本次生成”的代码来自当前工作区。其他示例随段落链接到实现、规范或示例工程。

| 阅读入口 | 要解决的问题 |
| --- | --- |
| [1　加法实例](#case) | 在源码、IR 和数据包中，哪里还能看见一次函数调用？ |
| [2　工程与前端](#frontend) | 多个文件如何形成同一个程序？ |
| [3　值、类型与位置](#types) | 编译器知道一个值的类型时，还需要知道什么？ |
| [4　模板与函数](#declarations) | 普通对象、工厂、泛型和实体模板怎样组织行为？ |
| [5　控制流与闭包](#control) | 循环、缺失值、求值顺序和回调怎样配合？ |
| [6　语义分析](#analysis) | 哪些事实可以越过分支、循环和调用？ |
| [7　命令与优化](#lowering) | 哪些值必须落入记分板或存储？哪些操作可以消除？ |
| [8　目标与数值](#targets) | 同一条浮点公式为什么会生成两套运算？ |
| [9　游戏接口](#world) | 如何访问实体、操作文本、跨游戏刻调度任务？ |
| [10　Kotlin MNI](#mni) | 宿主代码怎样生成可分析的语言操作？ |
| [11　库与数据包](#packaging) | 库作者、编译器、原版资源如何约定公开入口？ |
| [12　工具与复现](#verification) | 如何检查语义、生成命令和实际执行结果？ |

<a id="case"></a>
## 1　从一次加法看整个编译过程

### 1.1　先确定游戏可以观察什么

仓库的单元测试示例定义了 `add`。取该工程的副本，保留目标 1.21.8 和命名空间 `example.tests`，为实验添加下面的 `main`。这里有三个可以分别核对的动作：计算和、写入运行时变量、根据这个变量决定是否执行 `say`。[原始加法函数](../examples/unit-testing/src/main/mcfpp/math.mcfpp) · [工程配置](../examples/unit-testing/mcfpp.toml)

```mcfpp
func add(left: int, right: int): int {
    return left + right
}

func main() {
    external answer = add(1, 2)
    if answer == 3 {
        /say addition-ok
    }
}
```

`left` 和 `right` 是普通值参数。`external` 要求 `answer` 有游戏可访问的运行时表示。编译器可以在这个调用点求出和，但赋值必须体现在数据包里。最后一行的斜杠让作者直接写原版命令。编译器负责把它放到条件成立的执行路径。

### 1.2　读一次带类型的中间表示

中间表示（IR）记录编译器已经确认的程序操作。本次 `--dump-ir` 为 `add` 生成了如下连续四行。数字是本函数内的临时结果编号。第一行的 `read` 读取参数，第三行的 `int` 记录加法的结果类型。没有任何一行指定记分板名称。[IR 数据结构](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt) · [导出实现](../src/main/kotlin/top/mcfpp/io/IrTextDump.kt)

```text
%0 = read left: int
%1 = read right: int
%2 = + %0, %1: int
return %2
```

### 1.3　对照两份实际生成的命令

在 O0 下，`main.mcfunction` 先把实参保存到调用者的存储，再建立被调用者的帧。**帧**是一次调用存放参数、局部值和返回值的一组位置。下面三行是调用附近的连续节选。进入 `add` 后，当前帧位于 `[0]`，调用者的帧位于 `[1]`。调用结束时，先把结果复制给调用者，再删除当前帧。

```mcfunction
function example.tests:add_int_int
data modify storage mcfpp:system stack_frame[1].$ir.result_0 set from storage mcfpp:system stack_frame[0].return
data remove storage mcfpp:system stack_frame[0]
```

在 O2 下，本次 `main.mcfunction` 含有以下三条可执行命令，省略了源码注释。第一条直接写入 3。第二条仍然检查实际分数，匹配时转入包含真分支的辅助函数。`return run` 使当前函数从这条路径返回。条件失败时才执行第三条。生成名称中的数字只用于辨认本次产物。

```mcfunction
scoreboard players set main.answer.805.a0v mcfpp_default 3
execute if score main.answer.805.a0v mcfpp_default matches 3 run return run function example.tests:ir_block_1
function example.tests:ir_block_0
```

打开同一数据包中的 `add_int_int.mcfunction`，仍然能看到通用实现。第一条 `scoreboard players operation` 把左参数复制到返回槽，第二条用 `+=` 加上右参数。编译器只在能确定结果的调用点消除了调用。另一个调用者仍可传入游戏运行时才知道的两个数。[常量调用求值入口](../src/main/kotlin/top/mcfpp/analysis/PrimitiveCompiler.kt) · [调用与优化的条件](../src/main/kotlin/top/mcfpp/optimization/OptimizationPipeline.kt)

### 1.4　从文件定位入口

```text
build/unit-testing/
  pack.mcmeta
  data/minecraft/tags/function/load.json
  data/example.tests/function/main.mcfunction
  data/example.tests/function/add_int_int.mcfunction
```

本次 `pack.mcmeta` 的 `pack_format` 为 81。`load.json` 列出的函数是 `example.tests:load`，它负责项目加载。`main` 的资源 ID 是 `example.tests:main`，可用 `/function example.tests:main` 调用。把函数写进数据包，与把函数登记为加载入口，是两次独立的决定。[数据包链接器](../src/main/kotlin/top/mcfpp/io/DatapackLinker.kt)

<a id="frontend"></a>
## 2　工程、语法和声明如何进入编译器

### 2.1　工程定义编译边界

CLI 从当前目录向上寻找 schema 1 的 `mcfpp.toml`。`namespace` 给声明提供默认命名空间，`sourcePath` 指向正式源码，`targetPath` 指定输出目录。默认项目布局把源码放在 `src/main/mcfpp`，把测试放在 `src/test/mcfpp`。一个源文件还可以显式声明自己的 `namespace`。因此，定位函数要同时看声明、文件所属命名空间和工程配置。[工程定义](../src/main/kotlin/top/mcfpp/project/ProjectDefinition.kt) · [CLI 指南](cli.md)

根 Gradle 工程编译 CLI 和编译器。`:mcfpp-syntax` 从根目录的 `src/main/antlr` 生成词法器、解析器和访问器。`:mcfpp-library-model` 持有可发布的库模型和二进制编解码。编译器工具链使用 JDK 25，语法模块使用 `options.release.set(21)` 生成 Java 21 可加载的类。这样，使用 JBR 21 的 IDEA 插件可以直接消费同一套语法类。[模块清单](../settings.gradle.kts) · [语法模块构建配置](../mcfpp-syntax/build.gradle.kts) · [库模型构建配置](../mcfpp-library-model/build.gradle.kts)

### 2.2　目标版本先决定哪些源码参加解析

`#if MC >= 26.1`、`#elif`、`#else` 和 `#endif` 在 ANTLR 之前生效。预处理器按整数逐段比较版本号，记录嵌套分支。它用空白替代未选中的内容，保留源码偏移和行界。这样，一个低版本目标能跳过高版本声明，同时让后续诊断继续指向作者原来的行号。普通语言 `if` 则进入语法树，条件可以依赖运行时数据。[版本预处理器](../mcfpp-syntax/src/main/java/top/mcfpp/language/VersionPreprocessor.java)

词法器区分标识符、数值、字符串、换行和命令文本。解析器用 `compilationUnit` 组织命名空间、导入、类型别名、顶层语句和声明。换行或分号可以分隔语句。表达式规则处理调用、索引、成员选择和运算优先级。原版命令的文本片段与 `${...}` 表达式分别进入树，因此插值仍接受类型分析。连续多条命令可放进 `/{ ... }`。双引号字符串中的插值则会构造 `text`，见第 9 节。[词法规则](../src/main/antlr/mcfppLexer.g4) · [语法规则](../src/main/antlr/mcfppParser.g4)

### 2.3　为什么不能按文件从头翻译到尾

若一个文件调用另一个文件稍后声明的函数，编译器必须先知道后者的签名。模板继承和注解生成的成员也有同样要求。读入配置与库之后，公共调度器按以下顺序处理项目。[阶段调度](../src/main/kotlin/top/mcfpp/compiler/CompilationPipeline.kt) · [工程阶段实现](../src/main/kotlin/top/mcfpp/Project.kt)

| 阶段 | 此时要确定的事实 | 下游怎样使用它 |
| --- | --- | --- |
| `indexType` | 类型名称及声明归属 | 其他文件可以引用这些名称。 |
| `resolveField` | 字段、函数签名等声明关系 | 调用绑定获得候选，模板可以完成类型关系。 |
| `runAnnotation` | 源码注解及其作用目标 | 声明处理器取得请求，生命周期和文档等消费者取得元数据。 |
| `compile` | 完成跨文件声明，在正文前运行模板处理器，绑定表达式和控制流 | 可分析正文获得语义 IR、调用目标和诊断。 |
| `optimization` | 命令布局、调用约定、运行时依赖和初始化 | 产物生成器取得可发布的函数和资源。 |

`import namespace:*` 把一组声明纳入查找范围。显式导入可以选择具体名称，类型别名解析到原类型。局部变量独立于同名的外层变量。在内层声明的初始化式中，可以读取尚未被新绑定遮蔽的外层值。编译器按声明身份保存绑定，生成代码时不会因为两处恰好同名而共用一个槽。[文件作用域](../src/main/kotlin/top/mcfpp/model/scope/FileScope.kt) · [作用域与复制规则](type-system/conversions.md)

同一套阶段服务不同入口。库编译会话默认在已有错误时停止进入下一源码阶段。直接调用 `compile(config)` 使用继续执行阶段的策略。文档命令只需要声明准备，因而可以在函数体尚未实现时导出已经成立的 API。解析错误或声明错误仍会阻止导出。[编译流水线](../src/main/kotlin/top/mcfpp/compiler/CompilationPipeline.kt) · [文档导出约定](documentation.md)

<a id="types"></a>
## 3　类型、值和存储位置

### 3.1　一个变量有哪几种信息

以 `external answer = add(1, 2)` 为例。声明决定这个名字指谁，类型决定允许哪些操作，值事实描述编译器在某个程序位置知道什么，布局决定游戏从哪里读写。样例中，类型是 `int`，赋值表达式可化为 3，布局仍然需要记分板。把这几种信息拆开后，优化器可以消除加法，同时保留写分数的效果。[类型规范](type-system/specification.md) · [存储访问实现](../src/main/kotlin/top/mcfpp/analysis/StorageAccess.kt)

| 形式 | 绑定和写入 | 对游戏存储的影响 |
| --- | --- | --- |
| `var x = 1` | 初值可知，后续允许赋值。可变目标通常把字面量类型拓宽为普通类型。 | 可在编译期保存。运行时有需要时再物化，即生成实际存储。 |
| `const x = 1` | 要求完整编译期初值。约束覆盖该位置及后代字段、索引和集合内容。 | 若常量是地址，固定的是地址本身。目标分数仍可通过地址的 API 更新。 |
| `external x = 1` | 要求该类型具备运行时表示。 | 即使初值已知也要生成运行时写入。 |
| `<T>`、`<N: int>` | 分别绑定只读类型实参和只读值实参。 | 参与编译期选择或特化。普通值位置不能借 `any` 偷渡一个类型实参。 |

### 3.2　类型身份、重载和表示

编译器用 `TypeId` 表示类型身份。具名声明保留命名空间与所属声明的身份。泛型实例还包含构造器和各个实参。匿名对象合同由字段名、类型和可选性构成。类型别名透明地引用原类型。这样，两个命名空间中的同名枚举可以保持不同，字段顺序不同的等价结构也可以按同一合同检查。[类型身份](../src/main/kotlin/top/mcfpp/type/TypeId.kt) · [类型规范](type-system/specification.md)

重载从实参向形参查询。精确匹配优先，其次考虑子类型兼容、`int` 到 `float` 的提升以及 `object`、`any` 接收能力。并列候选需要能选出最具体的一项。否则编译器报告歧义。选择期间只比较兼容性，命令生成发生在选择之后。这个顺序可防止落选候选执行一次带副作用的转换。[重载与转换规范](type-system/specification.md)

`object` 提供统一的静态超类型，通过它访问的成员由公共签名决定。`any` 表示类型已擦除。若分析能确定实际类型，仍可据此绑定操作。若多条路径传来不同类型，则需要显式解释才能使用特定成员。运行时载荷没有因此多出类型标签。`DataObject` 是数据模板基类。`nbt` 是原始 NBT 数据。NBT 是 Minecraft 表示有类型的标量、列表、数组和复合标签的格式。[类型和擦除规则](type-system/specification.md)

隐式 `int → float` 和显式 `toFloat(x)` 都可能需要目标后端生成转换。`as` 创建另一个类型视图，保留原位置和编码。把该视图赋给新变量，普通值赋值会复制载荷。若用 `as float` 解释一个整数，原来的整数不会自动获得浮点布局。需要数值转换的代码应调用转换函数。比如 `toByte(128)` 取低八位后得到有符号值 −128。`bool` 即使用字节编码，仍具有独立的语言类型。[转换合同与支持矩阵](type-system/conversions.md)

### 3.3　普通值、位置和显式引用

编译器用 `Symbol` 标记声明，用 `Place` 表示声明根和通向字段或元素的路径。`Location` 额外记录已经求值的下标、键、帧或实体来源。假设赋值左侧是动态列表元素，而右侧调用会修改索引变量。编译器必须先捕获左侧的地址，再执行右侧。写回时重新读取索引会把值交给另一个元素。这个要求解释了 IR 中为什么需要独立的地址捕获操作。[IR 的读写与捕获](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt) · [位置规则](type-system/specification.md)

`ScoreRef` 保存计分目标及分数持有者的地址。`NBTRef<T>` 保存能够定位到类型 `T` 的 NBT 地址。引用值可以复制、传参或返回。复制引用会保留同一个目标。下面从仓库示例节选：把 `current` 改指第二个字段后，`copied.set(10)` 仍会写第一个字段。相反，复制一个普通列表后再修改副本，原列表保有自己的内容。[引用示例](../examples/references/src/main.mcfpp) · [引用值合同](type-system/reference-values.md)

```mcfpp
var current: NBTRef<int> = nbtStorageRef<int>("example:references", "first")
const copied = current
current = nbtStorageRef<int>("example:references", "second")
copied.set(10)
```

`tryRead { value -> ... }` 读取一次。成功时它同步调用回调，将读取快照作为参数，并返回 `true`。目标缺失时跳过回调并返回 `false`。已有分数 0 仍然读取成功。要把计算结果写回目标，需要调用 `set`。这个区分对计分玩法很实际：可以给第一次参加的玩家初始化分数，同时允许已有玩家的分数恰好为零。[积分玩法](../examples/stdlib/score-game/src/main.mcfpp)

### 3.4　集合、枚举与 NBT 编码

`list<T>` 维护元素顺序，支持索引、插入、删除和高阶遍历。`ImmutableList<T>` 提供只读列表接口，泛型参数仍按不变关系检查。`dict<T>` 用复合标签的字段组织同类值。`map<T>` 用条目保存字符串键及其值，允许把键当作数据传入。选择容器会改变寻址方式。例如，取 `map` 的条目投影得到独立快照，修改投影不会更新原映射。动态字典键、旧版本异构列表等操作还要满足目标编码能力。[集合转换与布局](type-system/conversions.md) · [集合接口](standard-library.md)

NBT 的 byte、short、long、double 和专用数组各自保留宽度及标签种类。把一个 long 复制到另一个 NBT 位置时，经由 32 位记分板会丢失高位。`toNBT` 需要保留来源所规定的编码。枚举又多一层映射。在 `enum Mode { idle, active=1b }` 中，`Mode.active.value` 是声明序号，`.identifier` 是名称，`.data` 才是绑定的字节。写入 `NBTRef<Mode>` 保存这个标签，读取未知标签会跳过成功回调。这允许枚举直接描述世界中已有的数据。[枚举与 NBT](type-system/specification.md) · [转换与数组](type-system/conversions.md)

<a id="declarations"></a>
## 4　怎样组织一组有关联的数据和行为

### 4.1　用字段合同说明一个函数真正需要什么

仓库的 `Position` 要求两个整数字段。它的工厂显式返回完整对象。`{ x, y }` 分别从词法作用域读取 `x` 和 `y`，相当于给同名字段赋值。下面选取示例中的两个声明。[完整类型组合示例](../examples/type-composition/src/main.mcfpp)

```mcfpp
data Position {
    var x: int
    var y: int

    new(x: int, y: int) { return { x, y } }
}

func total(position: Position): int { return position.x + position.y }
```

在这个例子中，`total(Position(1, 2))` 有足够的字段计算和。例程还把带有 `x`、`y`、`extra` 的匿名对象传给同一个函数。多出的字段没有破坏 `total` 的要求。这就是开放的结构合同。调用者也可以把参数直接声明为 `{ name: string }`，只要求一个字符串字段。对成员的 `private` 或 `protected` 访问另按声明归属检查，字段形状相同不会授予这些权限。[类型规范](type-system/specification.md)

`data Marker: Position, Named` 合并父合同和本地字段，数据使用一个扁平布局。同一祖先经两条路径引入的字段只计算一次。不同来源的同名字段需要同时满足各自的类型和存在要求。若必需字段不能同时满足，合同无法构造。一般的交叉类型 `(A & B)` 也要求同时满足两侧。联合类型 `(A | B)` 可以容纳两侧的值，读取成员须在两侧都成立，写入则须满足每个可能分支。[继承与工厂合同](inheritance/implementation-contract.md)

### 4.2　构造、访问器和共享状态

`Position(1, 2)` 通过普通重载规则选择 `Position.new(1, 2)`。工厂没有可供逐字段填写的隐式 `this`。每条可达成功路径都要显式返回满足所属模板合同的值。子工厂可以先调用 `Position.new(x, y)`，读取返回值的字段，再组合自己的完整对象。所有必需字段都有相应本地初值时，编译器可生成无参工厂；显式的无参 `new` 可以取代它。[工厂和初值规则](type-system/specification.md) · [工厂调用样例](../examples/type-composition/src/main.mcfpp)

普通实例方法有接收者 `this`。数据继承组合字段合同，方法保留原声明者，接收者按类型合同参与绑定。普通数据模板的父列表不建立按顺序覆盖方法的虚表。实体模板另有自己的继承与 `summon` 覆盖规则，见第 9 节。共享状态可用 `object data` 组织。编译器准备被使用的对象及其初始化依赖，并把对象初始化命令放在相关运行时资源准备之后。[数据继承](inheritance/implementation-contract.md) · [对象初始化次序](../src/main/kotlin/top/mcfpp/Project.kt)

属性把“读取字段”与“如何取值”分开。`{ get }` 可公开一个有后备位置的只读值，`{ get = this.count * 2 }` 可每次计算结果，setter 可把写入映射到别的位置。只读属性仍可以从世界读取动态数据。`const` 字段则固定编译期值。嵌套模板 `Outer.Inner` 有限定名称，声明归属于外层，但创建内层值不需要隐式外层对象。[字段、访问器和子模板](type-system/specification.md)

### 4.3　泛型、扩展与不同的函数形式

`Box<T>` 可以让字段和方法共享一个元素类型。`Box<int>` 与 `Box<string>` 的类型身份不同。只读值参数 `<N: int>` 还允许声明用一个编译期数值决定自己的固定字段或展开方式。编译器为需要具体实现的调用构造特化键，并按键复用实现。普通函数接收的每一组整数实参不会自动成为一个新的泛型实例。第 1 节的常量调用优化也不改变 `add(int, int)` 的公共签名。[特化键](../src/main/kotlin/top/mcfpp/analysis/SpecializationKey.kt) · [函数体准备](../src/main/kotlin/top/mcfpp/analysis/PrimitiveBodyPreparation.kt)

泛型参数默认不变。声明 `out` 表明参数出现在协变位置，`in` 表明参数出现在逆变位置。例如，一个可写容器若允许把较窄元素的容器当作较宽容器，调用者就能写入原容器无法接受的值。因此，类型检查还要检查参数在嵌套签名中的输入、输出位置。这里比较子类型关系，数值提升不会自动使两个容器兼容。[方差与重载](type-system/specification.md)

普通 `func` 给函数命名并定义参数和结果。扩展函数把一个类型用作接收者，使调用者可以用成员形式调用。模板可以声明运算符实现，让绑定器把相应表达式接到函数。显式 `inline func` 在调用位置展开正文，与 O2 根据代价自动内联普通调用有不同触发条件。语法还单列了 `const func` 的声明，当前工程有对应声明对象和编译期访问器。本文的常量调用实验仅使用普通 `func`，其结果只说明该调用满足本次求值条件。[函数声明语法](../src/main/antlr/mcfppParser.g4) · [显式内联函数](../src/main/kotlin/top/mcfpp/model/function/InlineFunction.kt) · [编译期函数实现](../src/main/kotlin/top/mcfpp/compiletime/CompileTimeFunction.kt)

<a id="control"></a>
## 5　控制流、缺失值和函数值

### 5.1　条件、循环与求值顺序

`if` 和 `while` 需要布尔条件。`do ... while` 先执行正文，再判断是否重复。`break` 离开当前循环，`continue` 转入下一轮，`return` 离开当前函数或回调。这些出口决定后面哪些语句可达，也决定哪些路径需要保存返回值或释放帧。第 1 节 O2 的 `return run function` 就是把一个源程序分支出口映射到原版控制流的实例。[语句语法](../src/main/antlr/mcfppParser.g4) · [基本块出口](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt)

整数区间的 `for (i : range)` 先按顺序求值并保存两个端点。上界包含在区间内。每轮给循环变量一个独立的可变副本，因此循环体写 `i` 不会改写实际计数器。实现先判断本轮是否已经到达上界，再递增。这样，即使上界为 32 位整数最大值，计数器也不会在最后一轮溢出并重新开始。[区间与循环语义](type-system/conversions.md)

### 5.2　字段缺失需要单独的事实

模板字段 `var label: string?` 允许对象省略该字段。空字符串表示字段存在且内容为空。`obj.label = null` 删除可选字段，`obj.label != null` 检查其位置是否存在。因此 `null` 在这里有特定用途，不能当作任意局部变量、参数或集合中的普通值。[可选字段规则](type-system/specification.md)

| 表达式 | 何时执行右侧或后续操作 |
| --- | --- |
| `obj.label ?: "未知"` | 只在字段缺失时使用后备值。已有空字符串会原样返回。 |
| `obj.child?.method(arg())` | 接收位置存在时才计算参数并调用方法。 |
| `obj.value ?: return` | 缺失时退出当前函数或 lambda。存在时继续执行。 |
| `obj.value!!` | 作者直接承诺字段存在。编译器不会插入检查，也不会据此证明下一次读取安全。 |

在一条分支中证明字段存在，只能支持该路径内尚未失效的读取。若后续调用可能删除该字段，则之前的证明失效。若两条路径合流，其中一条没有字段，合流后的代码也不能继续假设存在。这就是类型检查需要追踪控制流的一个实际原因。[流事实与存在性分支](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt)

### 5.3　闭包保存哪些东西

```mcfpp
func makeAdder(base: int): (int) -> int {
    return { value -> base + value }
}
```

`makeAdder(3)` 返回函数值，用 4 调用得到 7。另一次 `makeAdder(8)` 创建独立环境，用 4 调用得到 12。局部捕获在创建时按值保存，回调看到只读快照，因此可以在创建者返回后调用。全局名称按调用时的原声明位置访问。实体选择器作为值捕获时，保存的仍是选择方式。调用时的执行者或世界状态可以与创建时不同。[同步 lambda 教程](lambda/tutorial.md) · [捕获类型边界](lambda/capture-types.md)

函数类型给出参数和返回类型。有明确的单参数目标时可以用 `it`。最后一个没有分号的表达式提供隐式结果。给它加分号，会把它变成没有隐式结果的语句。局部 `return` 只离开本次回调。若函数值在有限的已知目标之间动态选择，调用时还需选择与目标相配的环境。这些约束支持返回闭包、嵌套和重复调用，也解释了普通回调与需要静态正文的 MNI 内联回调为何有不同要求。[函数值与动态目标](lambda/tutorial.md) · [动态调用样例](../examples/lambda/dynamic/main.mcfpp)

对 `[1, 2, 3, 4]`，`filter { it % 2 == 0 }` 按源顺序选择 2 和 4。`fold(5) { acc, item -> acc + item }` 在原列表上依次得到 6、8、11、15。初始值决定空列表的结果，回调返回值决定下一轮的累积值。`any` 和 `all` 在答案已确定后短路。若谓词带有输出等副作用，优化器必须保留可观察到的执行次数和顺序。[集合示例](../examples/lambda/collections/main.mcfpp) · [标准库操作约定](standard-library.md)

<a id="analysis"></a>
## 6　从语法树到可验证的语义 IR

### 6.1　绑定名称，建立基本块

语法树可以说明 `left + right` 的左、右操作数各是什么表达式。绑定阶段继续确定两个名称分别引用哪项声明，以及此次加法采用什么类型。`PrimitiveCompiler.tryCompile` 准备当前函数及相关正文，发布声明身份、调用目标、效果和 `typedIR`。准备器还处理泛型特化、受支持的宏调用和引用读取回调。尚不能用这条路径表示的正文会记录具体回退原因。因而，见到一段合法的 MCFPP 代码，不能仅从其语法判断它一定走全部 TypedIR 优化。[正文编译入口](../src/main/kotlin/top/mcfpp/analysis/PrimitiveCompiler.kt) · [正文与回调准备](../src/main/kotlin/top/mcfpp/analysis/PrimitiveBodyPreparation.kt)

一个基本块是顺序执行的一组指令，末尾只有一个出口。多个基本块通过跳转构成控制流图（CFG）。下面是直接取自 `TypedIR.kt` 的定义。第 1 节的加法只有一个入口块，出口为 `Return`。`main` 的条件需要多个后继块。IR 还区分普通布尔分支、字段存在性分支和对已知记分板范围的分支。这些区别可直接为后端提供命令选择依据。[基本块、指令、出口](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt)

```kotlin
data class BasicBlock(val id: Int, val instructions: List<Instruction>, val terminator: Terminator)
```

### 6.2　沿可达路径传播事实

1. 分析器先把入口块放入工作队列。它为该块复制入口状态，并依次处理声明、读取、写入和调用。
2. 指令可以产生临时结果，也可以改变某个位置的事实。读取产生的是求值时的快照。以后写回原位置不会改写此前求出的结果。
3. 到达分支时，把相应状态传给可达后继。在汇合处，只保留各条可达路径共同成立的事实。
4. 若一条循环回边改变了某块的入口状态，重新处理受影响的块，直到事实稳定。这就是数据流分析中的不动点。[流分析实现](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt)

对同一个位置，分析器分别记录类型知识、值知识、初始化状态和字段存在性。例如，`dict<list<int>>` 能说明某个键存在时应如何读取列表。它无法证明某个具体键一定存在，更无法证明列表长度。一个分支给变量赋值、另一个分支未赋值时，合流点只能得到“可能已初始化”。若编译器把类型信息误用作初始化证明，就会在游戏中读取尚未写入的位置。[类型与值事实](type-system/specification.md)

### 6.3　副作用限制哪些事实能继续使用

IR 区分 `Pure`、`ReadsRuntime`、`Writes` 和 `Unknown`。`Writes` 能标出位置，并区分重新绑定声明与修改内容。若函数只更新对象的一个普通字段，分析可以针对重叠路径撤销事实。未知下标则可能与多个元素重叠，需要扩大失效范围。对效果不明的原版命令，编译器要保守地处理可观察状态，避免把旧缓存拿到命令之后使用。[指令效果定义](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt) · [效果与存储约束](type-system/specification.md)

例如，调用前求得的局部快照可以保持其值，但“世界中某计分目标仍等于 5”可能已被命令改变。两者即使曾经来自同一次读取，也不能一起传播。反过来，若程序不使用 `tp` 的结果，后端可以在条件允许时去除结果存储，传送本身仍须执行。前端的纯度、输出值是否存活、调用能否移除，是三个要分别证明的问题。[读写与调用分析](../src/main/kotlin/top/mcfpp/analysis/EffectAnalysis.kt) · [原生命令结果消除](../src/main/kotlin/top/mcfpp/optimization/mir/MirDeadCommandResults.kt)

### 6.4　状态归谁所有

`CompilationSession.open` 为当前线程安装新的 `CompilerState`。该状态保存工程、命名空间、临时编号、诊断、宏预算、调度器和本次 MIR 转换状态。关闭会话时先释放本次工程资源，再恢复外层状态。所有者线程和嵌套顺序受检查。因此，从代码中看到 `Project` 这个统一入口时，还要看其成员的实际状态所有者。[会话](../src/main/kotlin/top/mcfpp/compiler/CompilationSession.kt) · [状态清单](../src/main/kotlin/top/mcfpp/compiler/CompilerState.kt)

保存点解决另一个问题。宏或声明处理器可能已经添加成员、函数或诊断，随后才发现展开失败。`CompilerSavepoint` 在失败时按依赖顺序恢复声明、命名空间、文件和工程状态。成功的累计提交直接保留当前对象。回滚时也必须恢复查找视图，否则一次失败的宏可能留下一条仍然可见的名称。保存点负责编译器拥有的状态，宿主进程自行执行的任意 I/O 不在其中。[保存点实现](../src/main/kotlin/top/mcfpp/compiler/CompilerSavepoint.kt) · [文件查找视图](../src/main/kotlin/top/mcfpp/model/scope/FileScope.kt)

<a id="lowering"></a>
## 7　从语义 IR 到命令，再到可执行的数据包

```text
源码与导入的声明
  → 名称绑定、类型与效果
  → TypedIR 基本块和语义事实
  → 优化后的基本块、调用约定与物理布局
  → Minecraft IR（MIR）、函数与资源之间的引用
  → 链接、初始化、最终命令与数据包
```

### 7.1　第一次选择发生在语言层

规则能从类型和控制流直接推出时，可在 TypedIR 层变换程序。常量传播把已知值送到使用处，代数化简消去满足该数值类型规则的冗余运算，复制传播让使用者直接读取已捕获的原结果。公共子表达式消除需要证明两次计算的输入都未改变。控制流化简可以去掉不可达块，死值消除可以去掉无人读取的纯计算。某一步改变了图，后续步骤需使相关分析失效并重新检查。[优化流水线](../src/main/kotlin/top/mcfpp/optimization/OptimizationPipeline.kt) · [优化说明](optimization-backend.md)

| 级别 | 编译器可以做什么 | 读产物时应看什么 |
| --- | --- | --- |
| O0 | 保留类型检查、声明所需的编译期求值和目标必需的翻译。关闭可选优化。 | 实参传递、调用、分支和帧通常较容易逐步查找。 |
| O1 | 启用局部变换、控制流简化、调用保存与帧规划等。 | 临时值是否还需要搬运，分支和存储是否可以合并。 |
| O2（默认） | 在 O1 上试做自动内联、满足约束的封闭调用求值和列表融合。 | 调用是否仍存在，产生的中间列表是否仍有消费者。 |

内联要为被复制的声明、结果和基本块分配新的身份。它需按原顺序绑定实参，并将多个返回出口接回调用点。自动内联排除递归调用环，并估算变换前后的命令代价。估算会考虑计分、storage、实体 NBT、宏和调用，分支取较贵路径。这些权重供编译器比较方案。它们没有时间单位，不能据此换算服务器每刻耗时。[代价模型和内联条件](optimization-backend.md) · [估算实现](../src/main/kotlin/top/mcfpp/optimization/OptimizationPipeline.kt)

列表融合回答的是另一类问题。假设第一轮遍历构造一个中间列表，第二轮只消费它一次。若中间列表未暴露，且交错两轮的操作不会改变可见效果，O2 可以生成一个遍历，把生产出的元素直接交给消费者。若回调会输出文本或修改另一轮要读取的状态，这种改写可能改变顺序。实现会检查用途、循环形状和效果，并保留源列表的快照。[遍历匹配](../src/main/kotlin/top/mcfpp/optimization/ListFusion.kt) · [融合效果约束](../src/main/kotlin/top/mcfpp/optimization/ListFusionEffects.kt)

### 7.2　决定参数、临时值和返回值存在哪里

原版记分板可把一个整数放在“分数持有者、计分目标”这一对名称下，适合算术与比较。`storage` 是以资源 ID 命名的 NBT 存储，可容纳复合值、列表及帧。实体与方块也可各自拥有 NBT。后端依据实际类型、调用关系和访问方式选布局。第 1 节的 `mcfpp_default` 是目标名，`main.answer.805.a0v` 是该目标中的分数持有者。[物理布局与生成](../src/main/kotlin/top/mcfpp/backend/PrimitiveBackend.kt) · [MIR 位置模型](../src/main/kotlin/top/mcfpp/optimization/mir/MirModel.kt)

对于满足条件的标量调用链，参数和返回值可以使用函数专有的分数槽。对于需要 NBT 的封闭、非递归函数，静态帧可以复用一个函数专有的存储位置。存在重入时，需要证明每个仍然存活的值都能跨调用保存。实现可以对满足约束的标量做单独规划，其余情况保留动态帧。一个临时结果只有在调用之后还会被读取、且调用可能覆盖它时，才需要调用者保存。这比仅根据“函数有没有参数”决定是否压栈更精确。[调用约定选择](../src/main/kotlin/top/mcfpp/optimization/OptimizationPipeline.kt) · [临时结果存活性](../src/main/kotlin/top/mcfpp/optimization/ResultLiveness.kt)

后端将可达的非入口基本块映射到辅助函数。支持 `return run` 的目标可以直接转交控制权。旧目标需要保留自己的分支控制状态。动态命令插值也有版本条件：若插值需要游戏运行时的函数宏，而目标缺少该能力，后端报告源码错误。作者因此可以从诊断分辨“表达式类型不合法”和“目标游戏缺少所需指令”。[分支与插值生成](../src/main/kotlin/top/mcfpp/backend/PrimitiveBackend.kt)

### 7.3　第二次选择发生在 Minecraft 命令层

MIR 描述目标游戏实际具有的操作，例如分数比较、`execute` 子句、存储路径、函数调用和结果写入。它把帧槽和一般 NBT 路径表示为结构化位置。来自已有生成器的 `Command` 也可以进入转换边界。对无法识别的命令，MIR 保留文本和顺序。这样，优化器只对能解释读写范围和控制行为的部分应用改写。[MIR 模型](../src/main/kotlin/top/mcfpp/optimization/mir/MirModel.kt) · [命令解析与输出](../src/main/kotlin/top/mcfpp/optimization/mir/MirCodec.kt)

例如，实体方法写入整数字段后，紧随其后的读取可能仍能使用写入时的分数。如果能证明两次操作指向同一实体、同一路径，中间也没有可能修改它的调用，MIR 可直接转发这个分数。实体选择、调用或路径重叠会改变证明条件。类似地，去掉无用 `execute store result` 时，仍要保留其内部命令产生的世界效果。此时检查的是游戏位置和命令关系，前端的变量名已经不足以作决定。[实体字段转发](../src/main/kotlin/top/mcfpp/optimization/mir/MirEntityFieldForwarding.kt) · [结果存储消除](../src/main/kotlin/top/mcfpp/optimization/mir/MirDeadCommandResults.kt)

### 7.4　从可达资源倒推运行时初始化

一个库可以带有数学助手、引用访问器和每刻执行的函数。若把所有助手无条件加入加载过程，它们自己的初始化命令又会让相应依赖看起来“已被使用”。链接器先从工程函数、公开入口、项目资源以及生命周期标签建立根集合，再沿引用寻找需要保留的资源。运行时初始化依据这些命令决定应建立哪些计分目标、辅助存储和数学资源。[资源链接](../src/main/kotlin/top/mcfpp/io/DatapackLinker.kt) · [链接后的 MIR 程序](../src/main/kotlin/top/mcfpp/optimization/mir/LinkedMirProgram.kt)

实现中有一个很具体的例子。自动系统 tick 本身可能引用回收用的计分目标。计算真实需求时，编译器在满足优化条件的情况下暂时将该 tick 从标签中移出，再检查其他可达命令是否需要它。生成加载函数时则先创建运行时设施，再追加对象初始化代码。否则，构造对象时就可能读写尚未建立的目标。[初始化实现](../src/main/kotlin/top/mcfpp/backend/RuntimeInitialization.kt)

<a id="targets"></a>
## 8　相同源码在不同 Minecraft 版本上怎样运行

### 8.1　能力表控制代码选择

`TargetCapabilities` 为明确列出的版本登记数据包格式、函数宏、`return run`、异构列表、执行关系和浮点后端等能力。26.1 和 26.2 仍使用模拟浮点，26.3 选择原生数值提供器。另一个独立选择是标准库：默认的 `%std` 加载与工程目标匹配的预编译库和资源。仅改 `pack.mcmeta` 不能把另一版本的命令变为当前版本的实现。[目标能力表](../src/main/kotlin/top/mcfpp/command/TargetCapabilities.kt) · [标准库输入选择](../src/main/kotlin/top/mcfpp/library/compiler/LibraryInputs.kt)

### 8.2　实验：让两个目标编译同一棵表达式树

```mcfpp
func mix(a: float, b: float, c: float, d: float): float {
    return (a + b) * (c - d)
}
```

本次使用命名空间 `numeric`，分别以 O2 为 1.21.8 和 26.3 编译此函数。四个参数在函数体内都需要从运行时位置读取。下面保留实际运算名称，树图省略完整 NBT 路径，方便核对每个输入流向哪个操作。

| 目标 | 本次在函数文件中看到的内容 | 需要保存的中间量 |
| --- | --- | --- |
| 1.21.8 | 分别读取参数的 `sign`、`int0`、`int1`、`exp`，借助 `math.float:hpo/float/` 下的函数运算。 | 加法和减法的结果都要以分量表示，供后续乘法使用。 |
| 26.3 | 帧初始化后，一条 `data modify ... set compute default float` 将计算结果直接写入返回位置。 | 加法与减法作为子提供器嵌入乘法，两个中间结果无需各自写回 NBT。 |

```text
minecraft:mul
├── minecraft:add   ← a, b
└── minecraft:sub   ← c, d
```

融合要求中间结果的用途满足约束。若 `a + b` 被两处使用，或中间夹着可能改变输入位置的写入，后端需要保留适当的快照。运算树也保留原来的括号和舍入顺序。对非有限中间值还有一个可见差异：逐步物化时，每次安全读取都可能归零。嵌套提供器可以把该中间值传到外层才处理。因此不能把两种策略对所有特殊值的结果一概视为相同。[融合判定](../src/main/kotlin/top/mcfpp/optimization/NumberProviderFusion.kt) · [数值后端约定](float-providers-26.3.md)

### 8.3　数值精度属于语言与游戏的交界

旧浮点布局以八位十进制有效数字及四个整数分量保存值。26.3 使用 NBT float 和单精度提供器。整数 16777217 转为单精度会表示为 16777216。把旧世界保存的四分量复合标签直接作为新版本的 FloatTag 读取，也改变了物理格式。跨版本共享存档数据时，需要明确应用保存的是哪一种表示。[转换与持久化格式](type-system/conversions.md)

整数也有对应约束。记分板算术可以回绕，而原生整数提供器可能拒绝溢出。编译器先用区间推算加、减、乘的上下界。除法要排除零除数，并考虑最小整数除以 −1。只有得到足够的范围证据，相关算术链才适合改用提供器。对纯数值条件区域，实现还可沿各路径分别保留局部快照，尝试把分支合成一项提供器计算。[整数范围证明](../src/main/kotlin/top/mcfpp/optimization/IntegerProviderArithmetic.kt) · [条件区域分析](../src/main/kotlin/top/mcfpp/optimization/NumberProviderConditionals.kt)

数学标准库在这两套布局之上提供三角函数、取整、幂、根和插值。`isqrt` 即便先取得浮点近似，也会用整数校正，保证结果向下取整。`sin` 等函数接收弧度。`lerp(a,b,t)` 按 `a+(b-a)*t` 求值，允许外插。部分数学函数即使传入字面值仍生成运行时运算，以保留目标的算法和舍入。调用这类函数的表达式不能自动充当 `const` 初值。[数学标准库与数值边界](math.md)

<a id="world"></a>
## 9　游戏世界、标准库和调度

### 9.1　执行者与执行位置可以来自不同来源

Minecraft 命令有执行者、位置、旋转、维度等上下文分量。改变执行者并不必然改变位置。仓库的乘客示例先取得原实体所在空间，再遍历其直接乘客。传送目标取自内层执行者，目的位置取自外层空间。[乘客示例源码](../examples/entity-context/src/main.mcfpp)

```mcfpp
qwq.withPosCtx { posCtx ->
    posCtx.onPassengers { psgCtx ->
        tp(psgCtx.executor, posCtx.pos)
    }
}
```

在示例中 `qwq` 保存 `@s`。这段正文对应的原版操作是 `execute at @s on passengers run tp @s ~ ~ ~`。先取原执行者的位置，再把每只直接乘客作为执行者，最后在保留的位置传送该乘客。没有乘客就没有这一分支。单命令正文满足条件时可融合成这一条命令。多命令正文需要让每只乘客先完整执行一遍，不能把选择器拆开后对每条命令重新枚举。[上下文语义](entity-context.md) · [MIR 上下文融合](../src/main/kotlin/top/mcfpp/optimization/mir/MirContextRegionFusion.kt)

`context(space: PosContext)` 在函数签名中声明对空间的依赖。调用端按最近的词法作用域匹配可用来源，同层多个候选可以用命名参数消除歧义。函数类型保存这组依赖。`PosContext` 允许读位置与维度，`EntityContext` 提供已存在的执行者。借用外层上下文时，要在会覆盖该身份或空间的转换之前保存必要分量。把一个普通局部变量传入 `context(value) { ... }` 只提供依赖，真正切换命令环境需要调用相应的上下文入口。[上下文参数、能力与生命周期](entity-context.md)

### 9.2　模板、选择器与特定实体

保存 `@s` 或 `@a` 会保存选择方式。稍后执行时，游戏根据当时的执行者或玩家集合重新选择。需要保留一个特定实体时，可以使用携带身份的 `EntityRef<T>`。实体模板的普通字段属于生成配置，`entity var` 属于生成出的实体。例如样例先修改模板的初始数量，再调用两次 `summon`。每次都根据当时的模板配置初始化新实体，修改第一只实体的计数不会改写第二只。[实体模板实例](../examples/entity-template/src/main.mcfpp) · [成员和生成顺序](entity-templates.md)

实体模板支持父构造委托和覆盖 `summon`。`entity func` 以被引用的实体为执行者，调用位置、旋转与维度仍按调用处处理。通过 `entityByUUID<T>` 恢复引用时，类型参数来自调用者。要证实世界中的实体种类，需要 `checkType<T>()`。实体消失后，引用仍能保存身份，`exists()` 可以查询当前存在性。读取可缺失字段时可继续用 `tryRead`。[实体引用与显示属性](entity-display-scheduling.md)

后端如何按 UUID 找到实体也取决于版本。26.2 和 26.3 的实现可把 UUID 数组写入物品实体的 `Thrower`，再用 `on origin` 执行目标操作。这避免为每次访问都把数组转换为十六进制文本。实现提供共享载体及临时载体路径。临时路径会在操作后移除载体，并保存原操作的成功状态和结果。裸命令参数确实需要 UUID 文本时，转换仍发生在该边界。[UUID 访问实现](../src/main/kotlin/top/mcfpp/backend/UUIDOrigin.kt)

### 9.3　命令、字符串和面向玩家的文本

命令库将计分板、游戏规则、传送、物品操作等包装成带类型的函数或成员。例如 `Scoreboard.addObjective` 建立计分目标，实体的 `score["points"]` 再产生一个可读写地址。有些命令返回 `CommandResult`。`.success` 回答命令是否成功，`.result` 给出命令定义的数值。多目标传送可以成功且结果大于一，写玩法时应按实际需求选择字段。版本化的游戏规则同时给出名称和值类型。[常用命令与游戏规则](standard-library.md) · [命令结果示例](../examples/entity-context/src/main.mcfpp)

`string` 用于保存和计算字符串。长度按 UTF-16 单元计，截取采用左闭右开区间。一部分高级查询要求编译期字符串，动态拼接和截取也受目标函数宏能力限制。`text` 保存 Minecraft 文本组件，适合组合样式、翻译、悬停说明及点击操作。含插值的双引号字面量会从左到右求值，再把结果转为文本。下例里的 `label` 在构造时取得 `score` 的显示快照，后续计分变化不会改写这份已构造的文本。[文本构造与快照](text.md) · [字符串能力](standard-library.md)

```mcfpp
var label = "得分：${score}"
print(label)
```

### 9.4　一次调用怎样延续到下一游戏刻

展示动画样例捕获一个实体引用，然后注册 `tick { frame -> ... }`。任务从下一游戏刻开始运行，`frame` 从 0 计数。每轮先计算高度并通过 `transform.y` 的 setter 只写平移的 Y 分量，再检查 `return frame < 50`。所以第 50 帧也会写入，合计更新 51 次。返回 `false` 后，调度器结束本次登记并释放环境。[展示动画源码](../examples/display-animation/src/main.mcfpp)

`loop(10)` 等待十个游戏刻才执行第一轮，随后按同一间隔重复。`schedule(20)` 延迟一次，`schedule(0)` 在当前调用处同步执行。每次登记保存自己的局部值快照和时间参数。延迟回调从服务器调度入口取得命令上下文。若要继续操作原来的实体，捕获其引用比在下一刻重新解释 `@s` 更合适。数据包加载会清空旧的任务登记。[调度语义](entity-display-scheduling.md) · [调度运行时](../src/main/kotlin/top/mcfpp/backend/SchedulerRuntime.kt)

这套机制已经足以实现逐帧效果。设计记录还讨论了通用 `Result`、暂停函数、`await` 和 generator。那些设计需要保存任意暂停点的后续执行状态。本文把它们列作设计范围，现有工作流可直接复查的是同步闭包和上述调度 API。[跨刻执行设计记录](result-async-generator-lambda-design-2026-10-08.md)

<a id="mni"></a>
## 10　Kotlin MNI 如何扩展语言

### 10.1　先区分三种执行时间

| 机制 | 谁在什么时候运行 | 交给下一层什么 |
| --- | --- | --- |
| MNI 原生函数 | 编译器在 JVM 上调用 provider。 | 编译器值、写回操作或待游戏执行的命令。内建实现可通过 `NativeCallContext` 取得接收者、实参快照和上下文。 |
| MNI 宏 | 编译器在绑定调用后执行 Kotlin 构树代码。 | 经过检查的表达式或语句块。它可含运行时分支、循环和用户回调。 |
| Minecraft 函数宏 | 游戏运行数据包时使用当次提供的参数。 | 替换命令行中的参数并执行命令。目标版本必须支持这一机制。 |

MNI 工程可以由 `mcfpp init hello --mni` 生成。CLI 先编译 Kotlin/JVM 代码，取得实际运行 classpath，再编译 MCFPP 源码。已有 provider 还可以由 JAR 提供。安装到游戏世界的是生成的数据包，Kotlin 扩展运行在构建端。MNI 公共 API 自己维护版本，当前标识为 `0.2.0-experimental`。[MNI 教程](mni/tutorial.md) · [原生调用上下文](../src/main/kotlin/top/mcfpp/mni/NativeCallContext.kt) · [API 版本](../src/main/kotlin/top/mcfpp/mni/api/ApiVersion.kt)

### 10.2　一个实际宏如何生成运行时循环

仓库的 repeat 示例给宏写了显式的语言声明。左侧定义调用者看见的名称、参数和返回类型，右侧精确指定 JVM 入口。Kotlin `object` 用 `@JvmStatic` 提供公开静态方法，`@MNIMacro` 列出参数类型和返回类型。仅填写 `injectedBy` 不会公开宏。[MCFPP 声明](../examples/mni/repeat/project/src/main.mcfpp) · [Kotlin 实现](../examples/mni/repeat/provider/kotlin/example/mnirepeat/KotlinRepeatMacro.kt)

```mcfpp
func repeat(times: int, body: (int)->void): void = example.mnirepeat.KotlinRepeatMacro.repeat
```

以下代码节选自该方法的返回表达式。Kotlin 执行这段代码一次，创建两个局部变量和一个循环节点。实际迭代次数取决于运行时的 `limit`。每一轮把当前 `i` 提供给调用者的 MCFPP 回调，然后递增计数。回调中的局部 `return` 离开本次插入的正文，循环仍有机会执行递增。

```kotlin
context.quote.block {
    val iteration = local("i", literal(0))
    val limit = local("limit", times.value)
    whileLoop({ iteration.value lt limit.value }) {
        inlineVoid(body, iteration.value)
        iteration += 1
    }
}
```

若改用宿主 Kotlin 的 `for` 构树，重复次数必须在构建时确定，产物中可能出现多份正文。使用 DSL 的 `whileLoop` 则只构造一份循环。对返回值宏，provider 返回 `Expr<T>`，并用 `yield` 给出表达式结果。这个 `yield` 属于构树 API，与第 9 节设计记录中的 generator 产出值有不同的执行者。[宏控制流与表达式](mni/tutorial.md)

### 10.3　实参只应按源码顺序求值一次

注解列出的是类型，参数模式由 JVM 包装器推导。`Value<T>` 读取已绑定的值表达式；在宏中使用两次，不应让带副作用的源实参执行两次。`Const<T>` 需要完整的编译期值，适合决定生成几份代码。`InlineFn<T>` 提供可插入的静态回调正文。`Ref<T>` 描述编译器认可的可写位置能力。面向普通 MCFPP 调用者的 Minecraft 地址可以通过 `Value<ScoreRefT>` 等按值传入，复制的是地址描述。[参数模式](mni/README.md) · [公开引用边界](type-system/reference-values.md)

编译器先绑定调用目标，再为实参建立求值或地址捕获步骤。provider 构树后，编译器检查类型、作用域、控制流出口和上下文，再生成展开计划。能转换为 TypedIR 的计划会拼入调用者的基本块，包括实参准备步骤。含额外资源、助手或某些上下文区域的计划有自己的生成边界。按这一顺序工作，后续优化可以看到展开后的循环，却无需重新执行 Kotlin provider。[计划到 TypedIR 的转换](../src/main/kotlin/top/mcfpp/analysis/MacroPlanToTypedIR.kt)

展开深度和生成节点数受当前编译单元的预算约束。展开失败会携带宏签名和调用位置，保存点负责撤销不完整的编译状态。放弃保存点不会退还已分配节点的预算，因此反复尝试一个失败的嵌套展开也不能绕过上限。[展开预算](../src/main/kotlin/top/mcfpp/mni/expand/ExpansionBudget.kt) · [提交与恢复](../src/main/kotlin/top/mcfpp/compiler/CompilerSavepoint.kt)

声明处理器作用于另一阶段。编译器先完成所有文件的字段与继承关系，然后按源文件、声明、注解的顺序派发原始请求。处理器成功添加的方法可被接下来的普通正文绑定。生成的元数据不再次进入注解访问器，因此一个生成注解不会递归安排下一批处理器。这条约束让多文件工程中的生成顺序可解释。[模板处理器](../src/main/kotlin/top/mcfpp/mni/expand/TemplateProcessorRunner.kt)

<a id="packaging"></a>
## 11　预编译库、原版资源和发行产物

### 11.1　为什么库要保存函数正文

示例库的 `answer(value)` 创建 `MathBox` 并调用 `add`，随后 `add` 调用私有方法 `hidden`。消费者只写 `import fixture.package:*` 和 `answer(4)`。若包里只有公开函数名，编译器可以检查最外层调用，却无法生成内部私有调用和其中的原版命令。MCFPP 库因此保留声明、环境、类型、常量、结构化正文、注解、运行时绑定和资源记录。消费者在自己的编译会话中恢复声明关系，再分析需要的正文。[生产方](../examples/libraries/producer/src/library.mcfpp) · [消费方](../examples/libraries/consumer/src/main.mcfpp) · [库实例操作说明](../examples/libraries/README.md)

库模型使用独立的协议对象。发布文件不会携带 JVM 类加载器、可变编译器对象或某次 ANTLR 解析器的活引用。`bin.mclib` 采用分节容器，头部含标识、版本、总长度和分节数。每节记录编号、必需标记和长度。写入器按编号排序，读取器先检查格式版本和边界，再解码模型并检查清单。当前源码的写出版本为 **6**。模型读取器向容器层传入的最低版本为 **4**，读入后还要通过清单及语义校验。旧设计文档标题中的 v1 或 v2 不能用来判断当前输出版本。[容器编解码](../mcfpp-library-model/src/main/kotlin/top/mcfpp/library/format/LibraryWire.kt) · [模型读取与校验](../mcfpp-library-model/src/main/kotlin/top/mcfpp/library/format/LibraryModelCodec.kt)

导入时，编译器先暂存整批库输入，再 `bindAll()`，最后 `commit()`。这样，较早暂存的声明也可以引用稍后才读入的库。提交后再恢复各声明的查找环境，保留尚未物化的延迟成员。原作者、声明身份和资源所属模块都需要保留下来，避免两个库中的同名私有函数误绑定到一起。[收集与提交实现](../src/main/kotlin/top/mcfpp/library/compiler/LibraryInputs.kt)

### 11.2　包依赖和 JVM 扩展各有自己的输入

`mcfpp-packages.json` 声明 MCFPP 包坐标及允许的版本范围，`mcfpp.lock` 固定实际解析结果。`install` 准备依赖，`build` 和 `test` 会准备依赖后继续各自工作。`--locked` 要求已有可用的锁，`--offline` 要求所需制品已在本地。启用 MNI 时，JVM 插件及 Maven 依赖还涉及 `mcfpp-mni.lock`。这几个文件回答不同问题：源码允许选什么、上次选了什么、JVM 编译扩展需要什么。[CLI 依赖约定](cli.md) · [工程包处理](../src/main/kotlin/top/mcfpp/project/ProjectPackages.kt)

CLI 与包管理桥接在编译前准备锁图和制品。一次性宿主 API 消费已准备好的输入，核对包身份、版本和依赖顺序，再为本次编译装配库与 provider。标准库 `%std` 同样通过库导入路径提供语言声明。运行时资源按目标版本和模块归属参与链接。这样，库中的实体 API 与最终游戏使用的命令具有同一目标版本。[宿主会话实现](../src/main/kotlin/top/mcfpp/library/api/LibraryCompilerSession.kt) · [库与标准库桥接](library/compiler-bridge.md)

### 11.3　原版可以从一个稳定的资源 ID 回到 MCFPP

工程可同时含 MCFPP 源码、原版数据文件和客户端素材。示例把入口名固定为 `demo:on_use`。右侧指向带大写字母的 MCFPP 声明名 `handleUse`。进度奖励引用左侧的 ID，编译器生成包装函数来执行调用约定。[示例 TOML](../examples/vanilla-integration/mcfpp.toml) · [回调源码](../examples/vanilla-integration/src/main/mcfpp/main.mcfpp)

```toml
[entrypoints]
"demo:on_use" = "demo:handleUse"
```

1. 玩家满足原版进度条件，进度奖励调用 `demo:on_use`。
2. 包装函数调用带有 `@Run` 的 `handleUse`。该声明必须是可唯一定位的公开普通顶层函数，无参数，返回 `void`。
3. `handleUse` 可再用 `/function demo:effects` 调用手写函数，并撤销进度，使同一玩家可再次触发。

普通数据文件与生成函数冲突时会报告错误。工程可以为允许覆盖的路径显式声明 `resourceOverrides`。函数标签需要合并和去重，加载与 tick 的必要入口要保留。`data` 内容进入数据包，`assets` 内容进入独立资源包，各自生成 `pack.mcmeta`。组装过程检查 JSON 及已识别的项目内静态资源引用；冲突或缺失引用时保留上一次成功输出。[原版资源合并与输出](vanilla-resources.md)

`@Resource("effect")` 可以标记一个普通 `string` 参数。对能在编译期确定的实参，编译器按资源种类查工程、库和该版本的原版目录，找不到时可给出警告。若该目标没有相应原版快照，则不能凭空判定一个格式合法的原版 ID 缺失。运行时才知道的字符串也没有静态存在证明。这样，函数签名仍然接受字符串，编辑器却能在字面量处按正确种类补全。[资源参数说明](vanilla-resources.md) · [按版本加载的目录](../src/main/java/top/mcfpp/api/resources/VanillaResources.java)

### 11.4　开发制品、发行制品与构建缓存

`installShadowDist` 生成可以直接运行的 CLI 目录，本报告使用的就是该入口。发行任务还会裁剪生产依赖，对不同目标标准库的相同数据块去重，生成压缩包、源码快照和校验清单。源码快照依据发布时的工作区创建。要重现某个已分发的二进制，应对照发布清单及制品哈希，单独知道一个 Git 提交号并不足够。[发行制品与压缩流程](../RELEASE-NOTES.md) · [构建配置](../build.gradle.kts)

完整输出缓存也有适用范围。实现给编译器身份、选项、配置、源码、锁文件及资源内容计算指纹，命中时还检查输出是否存在且摘要一致。原生扩展可能读取额外文件，自定义库也能带来未被普通输入集合涵盖的信息。这种工程不能直接套用同一条缓存假设。调试、运行及其他产物变体的区分同样重要，因为它们对帧和源码位置有不同要求。[缓存键与命中条件](../src/main/kotlin/top/mcfpp/project/CompilationCache.kt)

<a id="verification"></a>
## 12　如何验证一个编译结果

### 12.1　先选与问题相符的观察位置

| 现象 | 首先检查 | 要回答的问题 |
| --- | --- | --- |
| 一段代码只在某个目标报错 | TOML 的 `version`、条件编译、目标能力表、标准库目标 | 该目标选了哪段源码，能否表示所需操作？ |
| 变量有类型却不能读取 | 声明身份、初始化状态、字段存在性和前驱分支 | 所有能到达此处的路径都提供了值吗？ |
| 源码中有调用，产物里找不到它 | `--dump-ir` 的语义 CFG、优化 CFG、pass 记录和最终命令 | 调用点是否被内联、折叠，或转入了辅助函数？ |
| 命令执行了，操作的实体或坐标不对 | `execute` 子句顺序、外层上下文来源、引用和调度时刻 | 目标实体和执行位置分别在哪一步确定？ |
| 游戏没有触发导出的函数 | `pack.mcmeta`、标签、稳定入口 ID、奖励或手写函数引用 | 文件已生成之后，哪个资源负责调用它？ |

本次导出得到 `01-compiled.ir`、`02-optimized.ir`、`03-linked.ir`。这些是不同阶段的快照名称。函数记录还可以同时包含语义块、优化块和已经产生的 pass 轨迹。读差异时应先定位相同函数，再看记录内的具体部分。仅比较文件大小不能说明调用次数、运行时分支和帧操作是否发生变化。[IR 输出实现](../src/main/kotlin/top/mcfpp/io/IrTextDump.kt) · [优化诊断选项](optimization-backend.md)

### 12.2　测试、断点、编辑器和 API 文档

MCFPP 源码测试写在 `src/test/mcfpp`。CLI 将测试和正式源码编译成数据包，Datapack Sandbox（DSB）再为每个测试建立独立世界。顺序是加载标签、当前测试文件的 `@BeforeEach`、测试函数、`@AfterEach`。断言累计失败，命令执行错误则可能中断本例。仓库的 `addition` 同时检查相等、不相等、真和假。仅用 `--list` 发现测试不会执行上述断言。[加法测试](../examples/unit-testing/src/test/mcfpp/math_test.mcfpp) · [执行器与报告](../src/main/kotlin/top/mcfpp/testing/McfppTestRunner.kt) · [源码测试指南](unit-testing.md)

调试构建 `--debug-info` 使用 O0，保留需要暂停的语句和帧。`mcfpp.debug.json` 把源文件范围、逻辑函数、实际函数与命令位置联系起来。变量可以对应编译期常量、分数、NBT 位置或已保存的调用者位置。IDEA 通过调试适配器协议（DAP）控制独立的 DSB 进程。暂停时的观察表达式从冻结状态读取，防止查看变量本身改变世界。没有运行时序列点的源码行不能建立有效断点。[调试流程和映射格式](debugger.md)

编译器还可输出 `mcfpp.run.json` 或 `mcfpp.render.json`，记录目标版本、数据包路径和适合运行的入口，供执行或预览工具使用。常规编辑功能通过配套 IDEA 插件和语言服务提供。语法模块解决解析复用，声明与成员目录给补全和导航提供语义输入。IDE 显示的声明、可运行入口和调试暂停点属于不同资料，遇到缺项时应检查对应产物。[运行与渲染入口导出](../src/main/kotlin/top/mcfpp/debug/RenderMetadata.kt) · [编辑器成员导出](../src/main/kotlin/top/mcfpp/doc/EditorValueMembersExporter.kt) · [配套工具入口](../README_CN.md)

`mcfpp doc` 通过声明阶段收集 API，将连续 `///` 注释、参数和返回说明、继承来源与符号链接导出为离线 HTML 或 JSON。它可以按可见性和依赖范围选择条目。重载链接可以给出参数类型消除歧义。这个工具适合核对作者公开的 API；检查函数体运行行为仍应执行生成的数据包。[文档格式与符号解析](documentation.md)

对于单文件 Playground，宿主可复用已经准备好的内核。首次请求加载标准库，并分别保存编译器模型和导入目录基线。每次请求使用独立输入和输出目录。返回前先收集脱离编译器对象的文件内容，再恢复基线。普通宿主会话只执行一次，内核则串行处理多个请求，并与普通宿主入口共用独占预约。若基线恢复失败，宿主根据 `kernelUsable` 决定重建运行时。这项限制与线程局部编译状态属于不同层次。[Playground 内核](../src/main/kotlin/top/mcfpp/library/api/PlaygroundCompilerKernel.kt) · [宿主接口和基线规则](library/playground-kernel.md)

### 12.3　复现本文的两个实验

**整数与分支。** 使用 JDK 25 和当前 CLI。复制 `examples/unit-testing` 到临时工程，保留其中已有的 `math.mcfpp`。仅将第 1.1 节的 `main` 函数放进副本的 `src/main/mcfpp/main.mcfpp`。在该副本目录中执行下列命令。在运行第二次构建前查看或复制第一份数据包，因为同一工程会更新相同的正式输出目录。

```shell
mcfpp build --offline -O0
mcfpp build --offline -O2 --dump-ir=ir
mcfpp test --offline --tests example.tests:addition --dsb-jar <本地DSB的JAR路径>
```

前两条命令分别观察第 1.3 节的调用和记分板赋值。第三条执行仓库自带的断言。若要单独观察本文添加的分支，用 DSB 加载对应数据包，先执行加载标签，再调用 `example.tests:main`。查看聊天输出，并从这一份 `main.mcfunction` 读取实际分数持有者，检查其 `mcfpp_default` 分数。这个步骤检验的是正式数据包入口。

**浮点公式。** 使用第 8.2 节的 `mix` 作为新工程的 `src/main/mcfpp/main.mcfpp`。将配置中的 `schema` 设为 1，`name` 和 `namespace` 都设为 `"numeric"`。分别为 `version = "1.21.8"` 和 `version = "26.3"` 运行 `mcfpp build --offline -O2`。比较两份 `data/numeric/function/mix_float_float_float_float.mcfunction` 的参数读取、计算和返回写入。

### 12.4　反例：关闭优化仍然拒绝给常量重新赋值

为了区分语义检查和可选优化，本次还在独立的 1.21.8 工程中，用 O0 编译了下面的完整程序。

```mcfpp
func main() {
    const limit = 3
    limit = 4
}
```

编译器以退出码 1 结束，给出的诊断是 `Cannot reassign const variable 'limit'`。这里没有需要消除的复杂计算。即使关闭可选优化，对声明位置的写入也必须通过第 3 节的可写性检查。这个例子还显示了诊断精度的实际边界：错误文字准确指出了变量名，本次行号和插入符却指向第 1 行的函数体起点，触发错误的赋值在第 3 行。[写入约束检查](../src/main/kotlin/top/mcfpp/analysis/TypedIR.kt)

### 12.5　本次验证的范围

| 对象 | 本次操作 | 观察结果 |
| --- | --- | --- |
| 工作区 CLI | 按仓库约定离线运行 `installShadowDist` | Gradle 构建成功，后续实验使用生成的本地启动脚本。 |
| 1.21.8 整数程序 | 分别构建 O0、O2，读取 IR、函数文件和加载标签 | O0 保留显式调用与帧操作，O2 在该调用点直接写入 3，并保留对运行时分数的条件判断。 |
| 两份正式数据包 | 分别在 DSB 执行加载和 `example.tests:main`，断言对应分数等于 3 | 两次断言通过，两份输出记录均含 `<Server> addition-ok`。 |
| 仓库自带加法测试 | 通过 CLI 和 DSB 单独运行 `example.tests:addition` | 1 个测试通过。它与上行正式入口实验使用不同的调用方式。 |
| 浮点公式 | 分别为 1.21.8、26.3 构建并读取目标函数文件 | 两次均生成数据包，分别观察到四分量运算和一条嵌套的原生浮点计算。本次比较范围是命令生成。 |
| 非法常量赋值 | 在 O0 编译第 12.4 节的独立工程 | 编译器拒绝重新赋值并返回 1。诊断指明变量名，位置落在函数体起点。 |

实验使用报告编写期间构建的 CLI。该工作区含未提交修改，编写期间也有并行编辑，因此本次结果对应当时的构建产物。启动时出现 ANTLR 版本提示和 JVM 弃用提示，合法样例均完成构建。其余章节依据链接的实现、合同和项目示例撰写。本次没有打开 IDEA、启动原版服务器或测量服务器每刻耗时。
