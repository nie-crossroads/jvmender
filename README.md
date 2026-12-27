# jvmender

面向 Java 遗留项目的升级工具。**P1 已提供 Maven 项目分析与独立 CLI**，可从可信本地目录或授权 Git 提交生成依赖清单。升级规划、代码迁移、每日任务、Web API、IDE 插件和 AI 修复仍在规划中。

| 想了解的问题 | 阅读入口 |
| --- | --- |
| 先做什么，交付后怎么验收 | [P0–P7 功能和验收用例](docs/roadmap.md) · [P0 实测记录](docs/acceptance/P0.md) · [P1 实测记录](acceptance/P1.md) |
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

集成测试启动仅监听本机回环地址的临时 PostgreSQL，验证迁移、MyBatis 读写、项目注册防重和活动任务防重。测试结束后关闭临时实例。模型配置测试使用内存样例。P1 测试需要本机 Git，在一次性临时仓库创建固定样例提交，用 Maven 离线解析样例。常规构建无需云端凭据、Gradle 或 Docker。

## 分析 Maven 项目

完成构建后，在根目录运行以下命令。第一条分析单模块样例，第二条启用多模块样例的 `prod` 配置，将 JSON 保存在样例目录外。

```powershell
.\scripts\jvmender.ps1 analyze --repo .\upgrade-cli\src\test\resources\fixtures\A --offline
.\scripts\jvmender.ps1 analyze --repo .\upgrade-cli\src\test\resources\fixtures\B --profile prod --offline > .\upgrade-cli\target\inventory.json
.\scripts\jvmender.ps1 analyze --help
```

其他平台使用 JDK 25 执行 `java -jar upgrade-cli/target/jvmender.jar analyze --repo . --ref HEAD`。分发时保留 JAR 旁的 `lib/`。CLI 可以独立运行，无需网站、数据库或模型配置。

- **本地源码**。传入可信项目根目录表示授权分析。普通目录按实际复制的文件计算 SHA-256，排除 `.git`、`target`、`.local`、本地私密配置等。Git 工作区有未提交改动时会拒绝默认分析，可用 `--ref HEAD` 明确选择已提交的版本。不要把重定向文件放进待分析的源码目录。
- **只读 Git**。将确认可信的完整 URI 同时传给 `--repo` 和 `--allow-repo`，通过 `--ref main` 选择分支，或传完整提交 SHA。默认拒绝远程地址，支持无凭据的 HTTPS 与本机 `file:///` 地址。禁用交互认证和重定向，暂不支持子模块、SSH 与私有凭据注入。只在本机 CLI 由操作人授予权限，其他调用方须独立提供授权集合。
- **构建环境**。目标使用 Maven 3.9.x，沿用本机 settings 和缓存。可用 `--java-home` 指定目标 JDK，`--profile` 可重复或以逗号分隔。`--offline` 仅约束 Maven 依赖访问。分析在临时副本中读取生效模型和依赖图，并执行 `validate`。扩展与插件可能运行代码，独立目录无法隔离恶意项目，仅分析已授权且可信的来源。
- **结果**。标准输出只含一个 UTF-8 JSON 对象。标准错误显示摘要或诊断。`schemaVersion=1`，`source` 标识快照，`build` 和 `modules` 记录运行 Maven 的 JDK、编译目标、测试配置与镜像线索。缺少依据的版本标为 `unknown`。`resolvedVersions` 按模块列出版本、作用域、入选路径、声明链 `managedBy` 和仲裁记录 `omitted`。只有退出 0、`status=analyzed` 且 `complete=true` 的清单才可供后续规划使用。参数错误退出 2，可重试故障退出 4，其余失败退出 5。失败清单清空模块和组件，并返回结构化 `error`。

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
