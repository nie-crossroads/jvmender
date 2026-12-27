# jvmender

面向 Java 遗留项目的升级工具，规划支持指定版本迁移和每日依赖安全修复。当前完成 **P0 基础工程**。可运行 Maven 集成测试、数据库只读检查和模型列表检查。项目分析、代码迁移、每日任务、Web API、IDE 插件和 AI 修复尚未交付。

| 想了解的问题 | 阅读入口 |
| --- | --- |
| 先做什么，交付后怎么验收 | [P0–P7 功能和验收用例](docs/roadmap.md) · [P0 实测记录](docs/acceptance/P0.md) |
| CLI、网站和插件如何共用升级引擎 | [系统架构与 Mermaid 图](docs/architecture.md) |
| 版本计划、接口、表结构、任务重试如何实现 | [详细技术设计](docs/technical-design.md) |
| OpenRewrite 内部如何工作，哪些能力可以借鉴 | [参考项目解析与 Mermaid 图](docs/openrewrite-architecture.md) |
| 项目名、仓库、包名和兼容范围 | [命名约定](docs/naming.md) · [GitHub 仓库](https://github.com/nie-crossroads/jvmender) |
| 在本仓库协作或复用启动流程 | [AGENTS.md](AGENTS.md) · [新项目启动清单与 Skill](docs/project-kickoff/SKILL.md) |

两张主图使用 Markdown 内嵌 Mermaid 源码，原有 PNG 和 SVG 保留在 [docs/diagrams](docs/diagrams/) 作为历史备份。每份架构文档都附有备份链接。

## 复用新项目启动流程

在已安装 Skill 的 Codex 会话中可以直接说「请用 `$project-kickoff` 规划一个新的本地 CLI，先给我架构与验收方案」。在其他机器上也可以直接阅读 [SKILL.md](docs/project-kickoff/SKILL.md)，或将整个 `docs/project-kickoff/` 目录复制到个人的 `~/.codex/skills/project-kickoff/`。当前项目的具体规则以 [AGENTS.md](AGENTS.md) 为准。

## 本地构建

项目采用 JDK 25、Spring Boot 4.1.4、MyBatis Spring Boot Starter 4.1.0 和 Maven 3.9.x。Windows 下从项目根目录执行以下命令。

```powershell
.\scripts\mvn25.ps1 verify
```

脚本优先使用 `JAVA25_HOME`，其次检查 `JAVA_HOME` 和本机已知的 JDK 25 安装目录。构建结束后恢复原环境。Maven 按[本机 settings.xml](https://maven.apache.org/settings.html) 解析本地仓库、镜像和代理，脚本不覆盖仓库路径。其他平台可用 JDK 25 直接运行 `mvn verify`。

集成测试启动仅监听本机回环地址的临时 PostgreSQL，验证迁移、MyBatis 读写、项目注册防重和活动任务防重。测试结束后关闭临时实例。模型配置测试使用内存样例。常规构建无需云端凭据、Gradle 或 Docker。

## 检查模型配置

完成构建后，可执行独立的只读检查。

```powershell
.\scripts\check-model.ps1
```

检查从本机 `.local/secrets/application-local.yml` 读取下列字段。下方为示例结构，已有 `spring.datasource` 时请保留它，在同级添加 `jvmender`。

```yaml
jvmender:
  ai:
    base-url: 'https://provider.example/v1'
    model: 'example-model'
    api-key: '<本地填写>'
```

已有的 `codeupgrade.ai` 配置仍可使用。如果配置了任意 `jvmender.ai.*` 字段，程序要求新配置完整，不会用旧密钥补齐新地址。

程序只向配置地址追加 `/models`，发起一次 HTTPS GET，按 `data[].id` 精确匹配模型。它不跟随重定向，不启动数据库，不上传代码或调用推理。退出码 0 表示匹配，2 表示配置有误，3 表示请求或响应异常，4 表示列表中没有目标模型。实际推理权限与补丁质量另在 P5 验证。

## 连接项目数据库

在项目根目录完成构建后，可用以下命令进行只读连接检查。

```powershell
.\scripts\check-db.ps1
```

命令显式加载 `.local/secrets/application-local.yml`，用 MyBatis 查询项目数量后退出。该文件使用 Spring Boot 的 `spring.datasource.url`、`username` 和 `password` 配置。文件只能保存在本机，不放入 `src/main/resources`。Git 忽略整个 `.local/` 以及同名本地配置文件。

数据库和 schema 均为 `codeupgrade`。应用使用专用账号 `codeupgrade_app`，运行时关闭 Flyway。后续结构变更在 [db/migration](upgrade-server/src/main/resources/db/migration) 新增版本脚本，由数据库所有者或有迁移权限的账号单独执行。已应用的迁移保留原样。新增表时同步检查[运行账号授权](scripts/grant-runtime.sql)。

| 业务范围 | 表 |
| --- | --- |
| 代码仓库、依赖快照和组件清单 | `project`、`inventory`、`component` |
| 公告源同步、漏洞公告、受影响组件 | `feed_state`、`advisory`、`finding` |
| 升级任务、关联的漏洞记录和执行日志 | `upgrade_job`、`job_finding`、`job_event` |

Flyway 单独维护 `flyway_schema_history`。避免把令牌、私钥、含凭据的仓库 URL 或原始环境变量写入任务与日志。
