# 貢獻指南

<!-- #BEGIN LANGUAGE_SWITCHER -->
[English](Contributing.md) | **中文** ([简体](Contributing_zh_Hans.md), **繁體**)
<!-- #END LANGUAGE_SWITCHER -->

## 貢獻指引

> [!NOTE]
> 歡迎參與 HMCL 的貢獻，也歡迎使用 AI 輔助。以下是社群共同遵守的約定，對所有貢獻者一致適用。

### 開始之前

- 提交前請先檢索既有 Issue 與 PR。回報問題須使用 Issue 範本，並確認該問題在最新預覽版中仍然存在。
- 新功能、重構及其他非簡單變更，建議先開 Issue 討論；小錯誤修正可直接提交。
- 與專案無關、重複提交，或明顯未經人工核實的生成內容，維護者可不進行詳盡審查而直接關閉。

### 基本原則

標題應能概括變更內容，使讀者無需打開 PR 即可理解，並保持時間線清晰：

- 請用簡潔、準確的語言擬寫標題，並在提交前複核。
- 中英文均可。不得添加自訂 `[標籤]` 式前綴，亦不得僅以 `fix #1234` 等編號參照作為標題。
- 標題將作為 squash 合併後的提交資訊，須遵循下節所述格式。
- 請按範本填寫 PR 正文，並保持時間線簡潔。
- 在評論、審查及其他貢獻交流中，請保持友好，並說明具體依據或建議。

### 命名與提交資訊

所有提交資訊與 PR 標題須遵循 Conventional Commits：`<type>(可選 scope): <subject>` (squash 合併時 PR 標題會成為提交資訊)。

- 冒號後須空一格，描述應簡明、準確；破壞性變更須使用 `!` 或 `BREAKING CHANGE:` 註腳。
- 範例：`feat(ci): 檢查語言檔案是否已同步`。
- 若使用生成式 AI，須在 PR 標題最末尾附加模型標識，例如 `feat(ci): ... [DeepSeek-V4.1-flash]`。
- 不符合上述格式的標題或提交資訊，須在審查前修正。

### 範圍與品質

- PR 目標分支為 `main`，每個 PR 應聚焦單一問題。
- 品質優先：宜重複使用既有實作，避免重寫；不得包含無效程式碼、無意義註解或無關檔案。
- 維護者要求修改或關閉貢獻時，宜給出簡要理由。

### 生成式人工智慧

歡迎使用 AI 輔助程式碼編寫、資料查閱、日誌分析與文件撰寫。本段依據社群討論中形成的共識：不因所用工具或貢獻者是否首次參與而區別對待，判定以實際變更與驗證情況為依據。以下為共同約定。

- 使用範圍：允許用 AI 輔助閱讀程式碼、查詢 API、補全片段、起草文件、分析日誌、編寫測試或產生完整實作；採用前宜自行判斷該任務是否適合自動化。
- 人工參與：產生結果須在提交前複核，並在本機完成建置與必要驗證；貢獻者須理解並能解釋所提交的每一行，包括其邏輯、例外處理及已知限制。
- 責任歸屬：貢獻者對全部提交內容負責。維護者提出的審查意見，宜由貢獻者理解、判斷後實施。
- 內容真實性：日誌、測試結果、基準資料與執行記錄須來自實際執行；不得將 AI 推測表述為已確認的結論或已驗證的證據。
- 揭露方式：使用生成式 AI 時，須在 PR 的「AI 使用情況」欄簡要列明工具、模型與用途，不得寫入原始碼或提交資訊；並須按「命名與提交資訊」一節在 PR 標題最末尾附加模型標識。
- 批量產生：批量產生且未經複核的變更 (slop)不視為有效貢獻。產生內容的數量不構成貢獻價值，不宜為增加變更規模而產生無實際作用的測試、文件或註解。
- 按貢獻類型：文件與翻譯類變更須人工校對，涉及 docs/ 三語版時須同步更新；i18n 語言檔案變更須執行 `./gradlew checkTranslations` 確認鍵同步；工作流程與建置指令稿變更須人工核對觸發條件與權限；涉及啟動、下載、帳戶等核心邏輯的變更，宜在 PR 中提供更充分的本機驗證說明。

### 本機檢查

提交前須執行 `./gradlew checkstyle checkTranslations`；Check Codes 工作流程將在 CI 上執行相同檢查。

## 構建 HMCL

### 環境需求

構建 HMCL 啟動器需要安裝 JDK 17 (或更高版本)。你可以從此處下載它: [Download Liberica JDK](https://bell-sw.com/pages/downloads/#jdk-25-lts)。

在安裝 JDK 後，請確保 `JAVA_HOME` 環境變數指向符合需求的 JDK 目錄。
你可以這樣查看 `JAVA_HOME` 指向的 JDK 版本:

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

### 獲取 HMCL 原始碼

- 透過 [Git](https://git-scm.com/downloads) 可以獲取最新原始碼:
  ```shell
  git clone https://github.com/HMCL-dev/HMCL.git
  cd HMCL
  ```
- 從 [GitHub Release 頁面](https://github.com/HMCL-dev/HMCL/releases)可以手動下載特定版本的原始碼。

### 構建 HMCL

想要構建 HMCL，請切換到 HMCL 專案的根目錄下，並執行以下指令:

```shell
./gradlew clean makeExecutables
```

構建出的 HMCL 程式檔位於根目錄下的 `HMCL/build/libs` 子目錄中。

## 除錯選項

> [!WARNING]
> 本文介紹的是 HMCL 的內部功能，我們不保證這些功能的穩定性，並且隨時可能修改或刪除這些功能。
>
> 使用這些功能時請務必小心，錯誤地使用這些功能可能會導致 HMCL 行為異常甚至崩潰。

HMCL 提供了一系列除錯選項，用於控制啟動器的行為。

這些選項可以透過環境變數或 JVM 參數設定。如果兩者同時存在，那麼 JVM 參數會覆蓋環境變數的設定。

| 環境變數                    | JVM 參數                                     | 功能                                   | 預設值                                                                                                       | 額外說明                                      |
|-----------------------------|----------------------------------------------|----------------------------------------|--------------------------------------------------------------------------------------------------------------|-----------------------------------------------|
| `HMCL_JAVA_HOME`            |                                              | 設定用於開啟 HMCL 的 Java              |                                                                                                              | 僅對 exe/sh 生效                              |
| `HMCL_JAVA_OPTS`            |                                              | 設定開啟 HMCL 時的預設 JVM 參數        |                                                                                                              | 僅對 exe/sh 生效                              |
| `HMCL_FORCE_GPU`            |                                              | 設定是否強制使用 GPU 加速繪製          | `false`                                                                                                      |                                               |
| `HMCL_ANIMATION_FRAME_RATE` |                                              | 設定 HMCL 的動畫幀率                   | `60`                                                                                                         |                                               |
| `HMCL_SCROLL_SPEED`         | `-Dhmcl.scroll.speed=<factor/percentage>`    | 調整平滑捲動中一般滾輪的預設速度倍率   | `1` (`100%`)                                                                                                 | 啟動時讀取。支援 `0.5` / `50%` 表示半速，`2` / `200%` 表示兩倍速。僅接受有限正數；小於 `0.0001` 的倍率以 `0.0001` 處理。無效值使用預設值。 |
| `HMCL_LANGUAGE`             |                                              | 設定 HMCL 的預設語言                   | 使用系統預設語言                                                                                             |                                               |
| `HMCL_NATIVE_DECORATION`    | `-Dhmcl.nativeDecoration=<true/false/auto>`  | 指定是否使用系統原生視窗裝飾           | `auto`                                                                                                       |                                               |
| `HMCL_UI_SCALE`             |                                              | 設定 HMCL 的 UI 縮放比例               | 遵循系統目前的縮放比例                                                                                       | 支援倍數 (1.5)、百分比 (150%) 或 DPI (144dpi) |
|                             | `-Dhmcl.dir=<path>`                          | 設定 HMCL 的目前資料存放位置           | `./.hmcl`                                                                                                    |                                               |
|                             | `-Dhmcl.home=<path>`                         | 設定 HMCL 的使用者資料存放位置         | Windows: `%APPDATA%\.hmcl`<br>Linux/BSD: `$XDG_DATA_HOME/hmcl`<br>macOS: `~Library/Application Support/hmcl` |                                               |
|                             | `-Dhmcl.self_integrity_check.disable=true`   | 檢查更新時不檢查程式完整性             |                                                                                                              |                                               |
|                             | `-Dhmcl.bmclapi.override=<url>`              | 設定 BMCLAPI 的 API Root               | `https://bmclapi2.bangbang93.com`                                                                            |                                               |
|                             | `-Dhmcl.discoapi.override=<url>`             | 設定 foojay Disco API 的 API Root      | `https://api.foojay.io/disco/v3.0`                                                                           |                                               |
| `HMCL_FONT`                 | `-Dhmcl.font.override=<font family>`         | 設定 HMCL 預設字體                     | 使用系統預設字體                                                                                             |                                               |
|                             | `-Dhmcl.update_source.override=<url>`        | 設定 HMCL 更新來源                     | `https://hmcl.huangyuhui.net/api/update_link`                                                                |                                               |
|                             | `-Dhmcl.authlibinjector.location=<path>`     | 設定 authlib-injector JAR 檔的位置     | 使用 HMCL 內置的 authlib-injector                                                                            |                                               |
|                             | `-Dhmcl.openjfx.repo=<maven repository url>` | 添加用於下載 OpenJFX 的自訂 Maven 倉庫 |                                                                                                              |                                               |
|                             | `-Dhmcl.native.encoding=<encoding>`          | 設定原生編碼                           | 使用系統的本機編碼                                                                                           |                                               |
|                             | `-Dhmcl.microsoft.auth.id=<App ID>`          | 設定 Microsoft OAuth App ID            | 使用 HMCL 內建的 Microsoft OAuth App ID                                                                      |                                               |
|                             | `-Dhmcl.curseforge.apikey=<Api Key>`         | 設定 CurseForge API 金鑰               | 使用 HMCL 內建的 CurseForge API 金鑰                                                                         |                                               |
|                             | `-Dhmcl.native.backend=<auto/jna/none>`      | 設定 HMCL 使用的本機後端               | `auto`                                                                                                       |                                               |
|                             | `-Dhmcl.hardware.fastfetch=<true/false>`     | 設定是否使用 fastfetch 檢測硬體資訊    | `true`                                                                                                       |                                               |

