# Contributing Guide

<!-- #BEGIN LANGUAGE_SWITCHER -->
**English** | 中文 ([简体](Contributing_zh_Hans.md), [繁體](Contributing_zh_Hant.md))
<!-- #END LANGUAGE_SWITCHER -->

## Contribution Guidelines

> [!NOTE]
> Contributions to HMCL are welcome, and AI-assisted work is welcome too. The notes below are shared agreements that apply to every contributor.

### Before You Start

- Before contributing, please search existing issues and pull requests. Bug reports must use the issue template and confirm the issue on the latest nightly build.
- For new features, refactors, and other non-trivial changes, opening an issue for discussion first is recommended; small bug fixes can be sent directly.
- Contributions that are off-topic, duplicative, or clearly generated without human verification may be closed without a detailed review.

### Basic Principles

A title should convey the change without opening the pull request, and keep the timeline clear:

- Write a concise, specific title in your own words, and review it before submission.
- Both English and Chinese are acceptable. Do not add custom `[tag]` prefixes, and do not use a bare issue reference such as `fix #1234` as the title.
- The title becomes the squash-merge commit message and must follow the format below.
- Complete the pull request body using the template, and keep the timeline concise.
- In comments, reviews, and other contribution discussions, please stay friendly and give specific reasons or suggestions.

### Naming and Commit Messages

All commit messages and pull request titles must follow Conventional Commits: `<type>(optional-scope): <subject>` (squash merges keep the PR title as the commit message).

- Use a single space after the colon; keep the subject concise and specific. Use `!` or a `BREAKING CHANGE:` footer for breaking changes.
- Example: `feat(ci): 检查语言文件是否已同步`.
- If generative AI was used, append a model tag at the very end of the pull request title, e.g. `feat(ci): ... [DeepSeek-V4.1-flash]`.
- Titles or commits that do not conform to this format must be corrected before review.

### Scope and Quality

- Pull requests target `main` and should address a single problem.
- Quality takes precedence over quantity: prefer reuse over rewriting, and do not include dead code, meaningless comments, or unrelated files.
- Maintainers should provide a brief reason when requesting changes or closing a contribution.

### Generative AI

AI assistance with code, research, logs, and documentation is welcome. This section follows the consensus of earlier community discussions: no distinction is made based on the tool used or whether a contributor is new; decisions are based on the change itself and how well it was verified. The list below is a set of shared agreements.

- Scope of use: AI may assist with reading code, looking up APIs, completing fragments, drafting documentation, analysing logs, writing tests, or producing complete implementations. Contributors should judge whether a task is suitable for automation before relying on it.
- Human involvement: Generated results must be reviewed before submission and built and verified locally; contributors must understand and be able to explain every line submitted, including its logic, error handling, and known limitations.
- Ownership: Contributors are accountable for the whole submission. Review comments should be understood and assessed by the contributor before being acted on.
- Factual accuracy: Logs, test results, benchmarks, and run records must come from actual execution; AI guesses must not be presented as confirmed findings or as verified evidence.
- Disclosure: When generative AI is used, briefly list the tools, models, and purpose in the AI Usage section of the pull request; disclosure must not go into the source code or commit messages. The model tag at the end of the pull request title must also follow the section on Naming and Commit Messages.
- Bulk output: Bulk unverified generated output ("slop") does not constitute a contribution. The volume of generated content is not itself a measure of value; avoid producing tests, documentation, or comments that serve no purpose beyond increasing the size of the diff.
- By contribution type: Documentation and translations require manual proofreading and, where the docs/ language versions are affected, consistent updates across all three. Changes to i18n language files require `./gradlew checkTranslations` to confirm key parity. Changes to workflows or build scripts require manual review of triggers and permissions. For core logic such as launching, downloading, or accounts, a fuller account of local verification in the pull request is recommended.

### Local Checks

Run `./gradlew checkstyle checkTranslations` before submission; the Check Codes workflow runs the same checks on CI.

## Build HMCL

### Requirements

To build the HMCL launcher, you need to install JDK 17 (or higher). You can download it here: [Download Liberica JDK](https://bell-sw.com/pages/downloads/#jdk-25-lts).

After installing the JDK, make sure the `JAVA_HOME` environment variable points to the required JDK directory.
You can check the JDK version that `JAVA_HOME` points to like this:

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

### Get HMCL Source Code

- You can get the latest source code via [Git](https://git-scm.com/downloads):
  ```shell
  git clone https://github.com/HMCL-dev/HMCL.git
  cd HMCL
  ```
- You can manually download a specific version of the source code from the [GitHub Release page](https://github.com/HMCL-dev/HMCL/releases).

### Build HMCL

To build HMCL, switch to the root directory of the HMCL project and run the following command:

```shell
./gradlew clean makeExecutables
```

The built HMCL program files are located in the `HMCL/build/libs` subdirectory under the project root.

## Debug Options

> [!WARNING]
> This document describes HMCL's internal features, which we do not guarantee to be stable and may be modified or removed at any time.
>
> Please use these features with caution, as improper use may cause HMCL to behave abnormally or even crash.

HMCL provides a series of debug options to control the behavior of the launcher.

These options can be specified via environment variables or JVM parameters. If both are present, JVM parameters will override the environment variable settings.

| Environment Variable        | JVM Parameter                                | Function                                                       | Default Value                                                                                                | Additional Notes                                                 |
|-----------------------------|----------------------------------------------|----------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------|
| `HMCL_JAVA_HOME`            |                                              | Specifies the Java used to launch HMCL                         |                                                                                                              | Only effective for exe/sh                                        |
| `HMCL_JAVA_OPTS`            |                                              | Specifies the default JVM parameters when launching HMCL       |                                                                                                              | Only effective for exe/sh                                        |
| `HMCL_FORCE_GPU`            |                                              | Specifies whether to force GPU-accelerated rendering           | `false`                                                                                                      |                                                                  |
| `HMCL_ANIMATION_FRAME_RATE` |                                              | Specifies the animation frame rate of HMCL                     | `60`                                                                                                         |                                                                  |
| `HMCL_SCROLL_SPEED`         | `-Dhmcl.scroll.speed=<factor/percentage>`    | Scales the default ordinary wheel speed in smooth scrolling    | `1` (`100%`)                                                                                                 | Read at startup. Supports `0.5` / `50%` for half speed and `2` / `200%` for double speed. Positive finite values only; factors below `0.0001` are raised to `0.0001`. Invalid values use the default. |
| `HMCL_LANGUAGE`             |                                              | Specifies the default language of HMCL                         | Uses the system default language                                                                             |                                                                  |
| `HMCL_NATIVE_DECORATION`    | `-Dhmcl.nativeDecoration=<true/false/auto>`  | Specifies whether to use the system's native window decoration | `auto`                                                                                                       |                                                                  |
| `HMCL_UI_SCALE`             |                                              | Specifies the UI scaling for HMCL                              | Uses the system's current scaling                                                                            | Supports scale factor (1.5), percentage (150%), or DPI (144dpi). |
|                             | `-Dhmcl.dir=<path>`                          | Specifies the current data folder of HMCL                      | `./.hmcl`                                                                                                    |                                                                  |
|                             | `-Dhmcl.home=<path>`                         | Specifies the user data folder of HMCL                         | Windows: `%APPDATA%\.hmcl`<br>Linux/BSD: `$XDG_DATA_HOME/hmcl`<br>macOS: `~Library/Application Support/hmcl` |                                                                  |
|                             | `-Dhmcl.self_integrity_check.disable=true`   | Disables self-integrity checks during updates                  |                                                                                                              |                                                                  |
|                             | `-Dhmcl.bmclapi.override=<url>`              | Specifies the API Root for BMCLAPI                             | `https://bmclapi2.bangbang93.com`                                                                            |                                                                  |
|                             | `-Dhmcl.discoapi.override=<url>`             | Specifies the API Root for foojay Disco API                    | `https://api.foojay.io/disco/v3.0`                                                                           |                                                                  | 
| `HMCL_FONT`                 | `-Dhmcl.font.override=<font family>`         | Specifies the default font for HMCL                            | Uses the system default font                                                                                 |                                                                  |
|                             | `-Dhmcl.update_source.override=<url>`        | Specifies the update source for HMCL                           | `https://hmcl.huangyuhui.net/api/update_link`                                                                |                                                                  |
|                             | `-Dhmcl.authlibinjector.location=<path>`     | Specifies the location of the authlib-injector JAR file        | Uses the built-in authlib-injector                                                                           |                                                                  |
|                             | `-Dhmcl.openjfx.repo=<maven repository url>` | Adds a custom Maven repository for downloading OpenJFX         |                                                                                                              |                                                                  |
|                             | `-Dhmcl.native.encoding=<encoding>`          | Specifies the native encoding                                  | Uses the system's native encoding                                                                            |                                                                  |
|                             | `-Dhmcl.microsoft.auth.id=<App ID>`          | Specifies the Microsoft OAuth App ID                           | Uses the built-in Microsoft OAuth App ID                                                                     |                                                                  |
|                             | `-Dhmcl.curseforge.apikey=<Api Key>`         | Specifies the CurseForge API key                               | Uses the built-in CurseForge API key                                                                         |                                                                  |
|                             | `-Dhmcl.native.backend=<auto/jna/none>`      | Specifies the native backend used by HMCL                      | `auto`                                                                                                       |                                                                  |
|                             | `-Dhmcl.hardware.fastfetch=<true/false>`     | Specifies whether to use fastfetch for hardware detection      | `true`                                                                                                       |                                                                  |
