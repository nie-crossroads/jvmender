# upgrade-plugin

此目录预留给编辑器插件。第一个适配器计划面向 IntelliJ IDEA，后续可加入 VS Code。

插件通过独立 CLI 进程或服务端 API 提交[统一任务请求](../docs/architecture.md#三种入口共享的任务协议)，负责选取仓库、展示差异和查看验证结果。插件不连接平台数据库，也不在编辑器进程内执行项目构建。
