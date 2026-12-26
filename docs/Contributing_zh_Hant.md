# 貢獻指南

<!-- #BEGIN LANGUAGE_SWITCHER -->
[English](Contributing.md) | **中文** ([简体](Contributing_zh_Hans.md), **繁體**)
<!-- #END LANGUAGE_SWITCHER -->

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
| `HMCL_WINDOW_CORNER_RADIUS` | `-Dhmcl.windowCornerRadius=<radius>`         | 設定主視窗的圓角半徑（邏輯像素）       | Windows 為 `4`，其他平台為 `16`                                                                              | 啟動時讀取。設為 `0` 使用直角，負數或無效值使用預設值。啟用系統原生視窗裝飾、最大化或全螢幕時無效。 |
| `HMCL_UI_SCALE`             |                                              | 設定 HMCL 的 UI 縮放比例               | 遵循系統目前的縮放比例                                                                                       | 支援倍數 (1.5)、百分比 (150%) 或 DPI (144dpi) |
|                             | `-Dhmcl.dir=<path>`                          | 設定 HMCL 的目前資料存放位置           | `./.hmcl`                                                                                                    |                                               |
|                             | `-Dhmcl.home=<path>`                         | 設定 HMCL 的使用者資料存放位置         | Windows: `%APPDATA%\.hmcl`<br>Linux/BSD: `$XDG_DATA_HOME/hmcl`<br>macOS: `~Library/Application Support/hmcl` |                                               |
| `HMCL_MINECRAFT_DIR`        | `-Dhmcl.minecraft.dir=<path>`                | 設定使用者遊戲目錄的初始路徑           | 系統預設的 Minecraft 資料夾                                                                                  | 不變更已儲存的遊戲目錄或目前工作目錄下的 `./.minecraft`。    |
| `HMCL_CACHE_DIR`            | `-Dhmcl.cache.dir=<path>`                    | 設定預設的檔案下載快取資料夾           | 設定的 Minecraft 資料夾                                                                                      | 下載設定中的自訂路徑優先。快取檔案儲存在 `<path>/cache` 下。 |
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

