# 守卫 AI

用 Minecraft 26.3 编译项目，并将生成的数据包放入测试世界。

```powershell
mcfpp build --project examples/stdlib/guard-ai
```

在测试世界运行 `/forceload add 0 0`，待区块加载后执行 `/reload`。池的载体设在该区块的高度 300。

在守卫预定位置执行 `/function example.guard_ai:admit`，创建并登记一个守卫。执行 `/function example.guard_ai:inspect_guard` 查看决策次数和行为阶段。执行 `/function example.guard_ai:wake` 将状态切到 `alert`，并要求下一轮遍历立即思考。

再次执行 `/reload` 后，`inspect_guard` 继续读取同一任务的状态。守卫首次执行决策时获得 `guard_ai.thought` 标签，警戒状态下的决策频率更高。

执行 `/function example.guard_ai:dismiss` 结束任务，守卫继续留在世界中。
