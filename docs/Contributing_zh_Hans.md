# 贡献指南

<!-- #BEGIN LANGUAGE_SWITCHER -->
[English](Contributing.md) | **中文** (**简体**, [繁體](Contributing_zh_Hant.md))
<!-- #END LANGUAGE_SWITCHER -->

## 贡献指引

> [!NOTE]
> 欢迎参与 HMCL 的贡献，也欢迎使用 AI 辅助。以下是社区共同遵守的约定，对所有贡献者一致适用。

### 开始之前

- 提交前请先检索既有 Issue 与 PR。报告问题须使用 Issue 模板，并确认该问题在最新预览版中仍然存在。
- 新功能、重构及其他非简单变更，建议先开 Issue 讨论；小错误修复可直接提交。
- 与项目无关、重复提交，或明显未经人工核实的生成内容，维护者可不进行详尽审查而直接关闭。

### 基本原则

标题应能概括变更内容，使读者无需打开 PR 即可理解，并保持时间线清晰：

- 请用简洁、准确的语言拟写标题，并在提交前复核。
- 中英文均可。不得添加自定义 `[标签]` 式前缀，亦不得仅以 `fix #1234` 等编号引用作为标题。
- 标题将作为 squash 合并后的提交信息，须遵循下节所述格式。
- 请按模板填写 PR 正文，并保持时间线简洁。
- 在评论、审查及其他贡献交流中，请保持友好，并说明具体依据或建议。

### 命名与提交信息

所有提交信息与 PR 标题须遵循 Conventional Commits：`<type>(可选 scope): <subject>` (squash 合并时 PR 标题会成为提交信息)。

- 冒号后须空一格，描述应简明、准确；破坏性变更须使用 `!` 或 `BREAKING CHANGE:` 脚注。
- 示例：`feat(ci): 检查语言文件是否已同步`。
- 若使用生成式 AI，须在 PR 标题最末尾追加模型标识，例如 `feat(ci): ... [DeepSeek-V4.1-flash]`。
- 不符合上述格式的标题或提交信息，须在审查前修正。

### 范围与质量

- PR 目标分支为 `main`，每个 PR 应聚焦单一问题。
- 质量优先：宜复用既有实现，避免重写；不得包含无效代码、无意义注释或无关文件。
- 维护者要求修改或关闭贡献时，宜给出简要理由。

### 生成式人工智能

欢迎使用 AI 辅助代码编写、资料查阅、日志分析与文档撰写。本段依据社区讨论中形成的共识：不因所用工具或贡献者是否首次参与而区别对待，判定以实际改动与验证情况为依据。以下为共同约定。

- 使用范围：允许用 AI 辅助阅读代码、查询 API、补全片段、起草文档、分析日志、编写测试或生成完整实现；采用前宜自行判断该任务是否适合自动化。
- 人工参与：生成结果须在提交前复核，并在本地完成构建与必要验证；贡献者须理解并能解释所提交的每一行，包括其逻辑、异常处理与已知限制。
- 责任归属：贡献者对全部提交内容负责。维护者提出的审查意见，宜由贡献者理解、判断后实施。
- 内容真实性：日志、测试结果、基准数据与运行记录须来自实际执行；不得将 AI 推测表述为已确认的结论或已验证的证据。
- 披露方式：使用生成式 AI 时，须在 PR 的「AI 使用情况」栏简要列明工具、模型与用途，不得写入源代码或提交信息；并须按「命名与提交信息」一节在 PR 标题最末尾追加模型标识。
- 批量生成：批量生成且未经复核的变更 (slop)不视为有效贡献。生成内容的数量不构成贡献价值，不宜为增加改动规模而生成无实际作用的测试、文档或注释。
- 按贡献类型：文档与翻译类改动须人工校对，涉及 docs/ 三语版时须同步更新；i18n 语言文件改动须运行 `./gradlew checkTranslations` 确认键同步；工作流与构建脚本改动须人工核对触发条件与权限；涉及启动、下载、账户等核心逻辑的改动，宜在 PR 中提供更充分的本地验证说明。

### 本地检查

提交前须运行 `./gradlew checkstyle checkTranslations`；Check Codes 工作流将在 CI 上执行相同检查。

## 构建 HMCL

### 环境需求

构建 HMCL 启动器需要安装 JDK 17 (或更高版本)。你可以从此处下载它: [Download Liberica JDK](https://bell-sw.com/pages/downloads/#jdk-25-lts)。

在安装 JDK 后，请确保 `JAVA_HOME` 环境变量指向符合需求的 JDK 目录。
你可以这样查看 `JAVA_HOME` 指向的 JDK 版本:

<details>
<summary>Windows</summary>

PowerShell:
```
PS > & "$env:JAVA_HOME/bin/java.exe" -version
openjdk version "25" 2025-09-16 LTS
OpenJDK Runtime Environment (build 25+37-LTS)
OpenJDK 64-Bit Server VM (build 25+37-LTS, mixed mode, sharing)
```

</details>

<details>
<summary>Linux/FreeBSD</summary>

```
> $JAVA_HOME/bin/java -version
openjdk version "25" 2025-09-16 LTS
OpenJDK Runtime Environment (build 25+37-LTS)
OpenJDK 64-Bit Server VM (build 25+37-LTS, mixed mode, sharing)
```

</details>

<details>
<summary>macOS</summary>

```
> /usr/libexec/java_home --exec java -version
openjdk version "25" 2025-09-16 LTS
OpenJDK Runtime Environment (build 25+37-LTS)
OpenJDK 64-Bit Server VM (build 25+37-LTS, mixed mode, sharing)
```

</details>

### 获取 HMCL 源码

- 通过 [Git](https://git-scm.com/downloads) 可以获取最新源码:
  ```shell
  git clone https://github.com/HMCL-dev/HMCL.git
  cd HMCL
  ```
- 从 [GitHub Release 页面](https://github.com/HMCL-dev/HMCL/releases)可以手动下载特定版本的源码。

### 构建 HMCL

想要构建 HMCL，请切换到 HMCL 项目的根目录下，并执行以下命令:

```shell
./gradlew clean makeExecutables
```

构建出的 HMCL 程序文件位于根目录下的 `HMCL/build/libs` 子目录中。

## 调试选项

> [!WARNING]
> 本文介绍的是 HMCL 的内部功能，我们不保证这些功能的稳定性，并且随时可能修改或删除这些功能。
>
> 使用这些功能时请务必小心，错误地使用这些功能可能会导致 HMCL 行为异常甚至崩溃。

HMCL 提供了一系列调试选项，用于控制启动器的行为。

这些选项可以通过环境变量或 JVM 参数指定。如果两者同时存在，那么 JVM 参数会覆盖环境变量的设置。

| 环境变量                    | JVM 参数                                     | 功能                                     | 默认值                                                                                                       | 额外说明                                      |
|-----------------------------|----------------------------------------------|------------------------------------------|--------------------------------------------------------------------------------------------------------------|-----------------------------------------------|
| `HMCL_JAVA_HOME`            |                                              | 指定用于启动 HMCL 的 Java                |                                                                                                              | 仅对 exe/sh 生效                              |
| `HMCL_JAVA_OPTS`            |                                              | 指定启动 HMCL 时的默认 JVM 参数          |                                                                                                              | 仅对 exe/sh 生效                              |
| `HMCL_FORCE_GPU`            |                                              | 指定是否强制使用 GPU 加速渲染            | `false`                                                                                                      |                                               |
| `HMCL_ANIMATION_FRAME_RATE` |                                              | 指定 HMCL 的动画帧率                     | `60`                                                                                                         |                                               |
| `HMCL_SCROLL_SPEED`         | `-Dhmcl.scroll.speed=<factor/percentage>`    | 调整平滑滚动中普通滚轮的默认速度倍率     | `1` (`100%`)                                                                                                 | 启动时读取。支持 `0.5` / `50%` 表示半速，`2` / `200%` 表示两倍速。仅接受有限正数；小于 `0.0001` 的倍率按 `0.0001` 处理。无效值使用默认值。 |
| `HMCL_LANGUAGE`             |                                              | 指定 HMCL 的默认语言                     | 使用系统默认语言                                                                                             |                                               |
| `HMCL_NATIVE_DECORATION`    | `-Dhmcl.nativeDecoration=<true/false/auto>`  | 指定否使用系统原生窗口装饰               | `auto`                                                                                                       |                                               |
| `HMCL_UI_SCALE`             |                                              | 指定 HMCL 的 UI 缩放比例                 | 遵循系统当前的缩放比例                                                                                       | 支持倍数 (1.5)、百分比 (150%) 或 DPI (144dpi) |
|                             | `-Dhmcl.dir=<path>`                          | 指定 HMCL 的当前数据文件夹               | `./.hmcl`                                                                                                    |                                               |
|                             | `-Dhmcl.home=<path>`                         | 指定 HMCL 的用户数据文件夹               | Windows: `%APPDATA%\.hmcl`<br>Linux/BSD: `$XDG_DATA_HOME/hmcl`<br>macOS: `~Library/Application Support/hmcl` |                                               |
|                             | `-Dhmcl.self_integrity_check.disable=true`   | 检查更新时不检查本体完整性               |                                                                                                              |                                               |
|                             | `-Dhmcl.bmclapi.override=<url>`              | 指定 BMCLAPI 的 API Root                 | `https://bmclapi2.bangbang93.com`                                                                            |                                               |
|                             | `-Dhmcl.discoapi.override=<url>`             | 指定 foojay Disco API 的 API Root        | `https://api.foojay.io/disco/v3.0`                                                                           |
| `HMCL_FONT`                 | `-Dhmcl.font.override=<font family>`         | 指定 HMCL 默认字体                       | 使用系统默认字体                                                                                             |                                               |
|                             | `-Dhmcl.update_source.override=<url>`        | 指定 HMCL 更新源                         | `https://hmcl.huangyuhui.net/api/update_link`                                                                |                                               |
|                             | `-Dhmcl.authlibinjector.location=<path>`     | 指定 authlib-injector JAR 文件的位置     | 使用 HMCL 内嵌的 authlib-injector                                                                            |                                               |
|                             | `-Dhmcl.openjfx.repo=<maven repository url>` | 添加用于下载 OpenJFX 的自定义 Maven 仓库 |                                                                                                              |                                               |
|                             | `-Dhmcl.native.encoding=<encoding>`          | 指定原生编码                             | 使用系统的本机编码                                                                                           |                                               |
|                             | `-Dhmcl.microsoft.auth.id=<App ID>`          | 指定 Microsoft OAuth App ID              | 使用 HMCL 内置的 Microsoft OAuth App ID                                                                      |                                               |
|                             | `-Dhmcl.curseforge.apikey=<Api Key>`         | 指定 CurseForge API 密钥                 | 使用 HMCL 内置的 CurseForge API 密钥                                                                         |                                               |
|                             | `-Dhmcl.native.backend=<auto/jna/none>`      | 指定HMCL使用的本机后端                   | `auto`                                                                                                       |                                               |
|                             | `-Dhmcl.hardware.fastfetch=<true/false>`     | 指定是否使用 fastfetch 检测硬件信息      | `true`                                                                                                       |                                               |

