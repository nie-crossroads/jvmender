# jvmender

面向 Java 遗留项目的升级工具。**P3 已提供指定版本升级的本地试点**。独立 CLI 从可信本地目录或授权 Git 提交生成清单和升级计划，在临时副本中逐步改写、构建和测试，导出可重放的补丁与验证报告。每日任务、自动发布、Web API、IDE 插件和 AI 修复仍在规划中。

| 想了解的问题 | 阅读入口 |
| --- | --- |
| 先做什么，交付后怎么验收 | [P0–P7 功能和验收用例](docs/roadmap.md) · [P0 实测记录](docs/acceptance/P0.md) · [P1 实测记录](acceptance/P1.md) · [P2 实测记录](acceptance/P2.md) · [P3 实测记录](acceptance/P3.md) |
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

集成测试启动仅监听本机回环地址的临时 PostgreSQL，验证迁移、MyBatis 读写、项目注册防重和活动任务防重。测试结束后关闭临时实例。模型配置测试使用内存样例。P1 和 P2 使用本机 Git 在临时仓库创建固定样例提交。首次构建会按本机 Maven 设置获取样例依赖，缓存齐备后可运行 `.\scripts\mvn25.ps1 -o verify`。常规构建无需云端凭据、Gradle 或 Docker。

完整 P3 验收还需本机 Git、JDK 8、JDK 17 和允许本机回环 HTTP。可在当前终端设置 `JAVA8_HOME`、`JAVA17_HOME` 后运行上述构建。Windows 脚本在变量缺省时也会查找 `E:\java\JDKSource\jdk8` 和项目下的 `.local\toolchains\jdk17*`，仅对本次构建生效。缺少目标 JDK 时相应集成测试会跳过，不能据此判定 P3 全部通过。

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

## 生成只读升级计划

在项目根目录完成一次构建后，使用以下 PowerShell 命令。样例 A 只需修改一个属性。样例 C 包含 Spring Boot 2.5.15 服务、Servlet 与 JDBC 引用、测试工具链和 Dockerfile。

```powershell
$samples = 'upgrade-cli/src/test/resources'
$out = 'upgrade-cli/target'
$inputs = @('--candidates', "$samples/planning/candidates.json", '--policy', "$samples/planning/policy.json")

.\scripts\jvmender.ps1 analyze --repo "$samples/fixtures/A" --offline > "$out/a.json"
.\scripts\jvmender.ps1 plan --inventory "$out/a.json" @inputs --dependency org.jspecify:jspecify:1.0.1 > "$out/a-plan.json"

.\scripts\jvmender.ps1 analyze --repo "$samples/fixtures/C" --offline > "$out/c.json"
.\scripts\jvmender.ps1 plan --inventory "$out/c.json" @inputs --jdk 17 --spring-boot 3.5.3 > "$out/exact.json"
.\scripts\jvmender.ps1 plan --inventory "$out/c.json" @inputs --spring-boot 3.5.x > "$out/line.json"
```

每次 `plan` 只读取指定的三个 JSON 文件，不拉取仓库、不执行 Maven、不写回项目。标准输出为一份计划或错误对象，摘要与诊断写入标准错误。请将重定向文件放在源项目外。旧版 P1 清单仍可用于普通依赖规划，框架升级需要重新分析以补齐声明、源码和配置证据。

| 退出码 | 状态 | 如何处理 |
| --- | --- | --- |
| 0 | `planned` | 检查 `inputs`、`requested`、`selected`、`rules`、`steps` 和 `files`。验证步骤尚未运行 |
| 0 | `no_change` | 目标已满足，没有待改文件 |
| 3 | `review` | 查看 `blockers` 的规则依据、原因和可选路径。步骤与文件列表为空 |
| 2 | `failed` | 检查参数、输入类型、协议版本和路径。运行 `jvmender plan --help` 查看选项 |

**候选与策略**均使用 `schemaVersion=1`。请为自己的仓库准备独立的[候选快照](upgrade-cli/src/test/resources/planning/candidates.json)和[策略](upgrade-cli/src/test/resources/planning/policy.json)。样例中的仓库 ID、可解析性和版本只用于固定测试，不代表线上仓库的当前状态。

- 候选按 `groupId:artifactId`、精确版本与仓库 ID 标识，`resolvable` 由快照提供。精确请求不自动换版。版本线如 `3.5.x` 按 Maven 版本顺序选择策略允许的最高可解析补丁。Boot 的 parent 与插件必须同时满足条件，过渡版和目标版都要符合随 parent 升级的 Boot 组件版本范围。显式锁定组件版本时转人工复核。
- 策略约束仓库、预发布、跨主版本、各组件闭区间、允许修改的相对路径、必测模块与冒烟测试。路径以 `/` 结尾表示目录前缀，其他路径精确匹配。禁止降级，未识别的策略字段转人工复核。
- 普通依赖支持本地直接版本、属性与明确的管理声明。升级外部 parent 或导入的 BOM 时，用 `--dependency` 指定该 POM 自身的坐标与目标版本，只改本地引用。无法从被管理组件推断 BOM 目标时转复核。框架路径当前限单模块 Boot 2.5.x、JDK 8 和明确的工具链声明，经 2.7.18 与 JDK 17 规划到 3.5.x。省略 `--jdk` 时选 17，显式要求 JDK 8 会被拦截。

计划以 SHA-256 绑定清单、构建环境、候选、策略和规则。重复输入可通过 `planDigest` 比对。`plan` 不生成补丁，`patchRef` 始终为空。

## 在独立副本中验证并导出补丁

执行 `apply` 表示确认运行所选计划。仅对可信项目操作，Maven 插件和测试可在本机执行代码。下面使用上节的 A 计划，输出到全新目录。确保分析与执行使用相同的源码、ref、profile、原始 JDK 和离线选项。

```powershell
$result = "$out/a-$([guid]::NewGuid())"
.\scripts\jvmender.ps1 apply --repo "$samples/fixtures/A" --offline --plan "$out/a-plan.json" @inputs --output $result
.\scripts\jvmender.ps1 apply --help
```

以下是 B 和 C 的完整命令。先在当前终端设置两个目标 JDK 路径。C 须在 JDK 8 下重新分析，保留过渡阶段的原始工具链。示例允许 Maven 下载尚未缓存的依赖。

```powershell
$samples = 'upgrade-cli/src/test/resources'
$out = 'upgrade-cli/target'
$inputs = @('--candidates', "$samples/planning/candidates.json", '--policy', "$samples/planning/policy.json")
$b = @('--repo', "$samples/fixtures/B", '--profile', 'prod', '--java-home', $env:JAVA17_HOME)
$c = @('--repo', "$samples/fixtures/C", '--java-home', $env:JAVA8_HOME)

.\scripts\jvmender.ps1 analyze @b > "$out/b.json"
.\scripts\jvmender.ps1 plan --inventory "$out/b.json" @inputs --dependency org.junit:junit-bom:6.1.3 > "$out/b-plan.json"
.\scripts\jvmender.ps1 apply @b @inputs --plan "$out/b-plan.json" --output "$out/b-$([guid]::NewGuid())"

.\scripts\jvmender.ps1 analyze @c > "$out/c8.json"
.\scripts\jvmender.ps1 plan --inventory "$out/c8.json" @inputs --spring-boot 3.5.3 --jdk 17 > "$out/c8-plan.json"
.\scripts\jvmender.ps1 apply @c @inputs --plan "$out/c8-plan.json" --target-java-home $env:JAVA17_HOME --output "$out/c-$([guid]::NewGuid())"
```

**如何看结果**。标准输出和输出目录的 `validation.json` 为同一份 JSON。目录必须在源码树外，父目录须已存在。每次 Maven 调用默认最多 300 秒，可用 `--timeout-seconds` 调整。执行过程不会把差异写回原项目，也没有提交或发布入口。

| 状态与退出码 | 证据和处理方式 |
| --- | --- |
| `verified`，0 | 使用 `patchRef` 指向的 `upgrade.patch`，以 `patchDigest` 核对文件的 SHA-256。可在相同基准的干净副本用 `git apply --check` 检查 |
| `no_change`，0 | 已达目标且基线验证通过，无补丁。对已应用补丁的副本先重新分析和规划，再执行新计划 |
| `review`，3 | `PLAN_STALE` 查看 `mismatches`，重新分析和规划。原有失败、零测试、测试减少、跳过或缺少必需探针均需复核 |
| `failed`，2、4 或 5 | 2 表示输入无效，4 为可重试故障（如超时），5 包含迁移回归和其他执行错误。检查 `error`、`stages` 和 `build.failure` |

`stages` 保存基线与各步的实际依赖树、变化组件、构建命令、测试数量、JVM 和探针。每个 `step-N.patch` 基于上一步，可按顺序重放，失败时仅供诊断。最终补丁直接基于原始快照。两个版本不能叠加应用。当前规则限可定位的 UTF-8 文本行内改写，遇到歧义、意外文件或疑似凭据时停止。C 的探针通过固定测试启动回环 HTTP 服务，其他项目要求启动检查但缺少对应证据时转复核。镜像只核对 Dockerfile 声明，`securityScan=not_run` 表示尚未执行 P4 漏洞复扫。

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
