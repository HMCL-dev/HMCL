import org.jackhuang.hmcl.gradle.addon.FormatJsonFile
import org.jackhuang.hmcl.gradle.addon.UpdateAddonProjectInfos
import org.jackhuang.hmcl.gradle.ci.GitHubActionUtils
import org.jackhuang.hmcl.gradle.ci.JenkinsUtils
import org.jackhuang.hmcl.gradle.download.DownloadDependencyFile
import org.jackhuang.hmcl.gradle.l10n.*
import org.jackhuang.hmcl.gradle.pack.CreateDeb
import org.jackhuang.hmcl.gradle.pack.CreateRpm
import org.jackhuang.hmcl.gradle.pack.ReleaseType
import org.jackhuang.hmcl.gradle.terracotta.TerracottaConfigUpgradeTask
import org.jackhuang.hmcl.gradle.terracotta.TerracottaConfigValidateTask
import org.jackhuang.hmcl.gradle.utils.ArtifactUtils.resolveArtifactFile
import org.jackhuang.hmcl.gradle.utils.ArtifactUtils.attachSignature
import org.jackhuang.hmcl.gradle.utils.ArtifactUtils.createChecksum
import org.jackhuang.hmcl.gradle.utils.PropertiesUtils
import org.jackhuang.hmcl.gradle.utils.OfficialBuildValueSource
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.shadow)
}

val projectConfig = PropertiesUtils.load(providers.fileContents(rootProject.layout.projectDirectory.file("config/project.properties")))
val minimumJavaVersion = projectConfig.getProperty("minimumJavaVersion").toInt()
val projectCopyrightYear = projectConfig.getProperty("copyrightYear").toInt()

val isOfficial = JenkinsUtils.IS_ON_CI || GitHubActionUtils.IS_ON_OFFICIAL_REPO

val versionType = providers.environmentVariable("VERSION_TYPE").getOrElse(if (isOfficial) "nightly" else "unofficial")
val versionRoot = providers.environmentVariable("VERSION_ROOT").getOrElse(projectConfig.getProperty("versionRoot") ?: "3")

val microsoftAuthId = providers.environmentVariable("MICROSOFT_AUTH_ID").getOrElse("")
val curseForgeApiKey = providers.environmentVariable("CURSEFORGE_API_KEY").getOrElse("")

val launcherExe = providers.environmentVariable("HMCL_LAUNCHER_EXE").getOrElse("")

val buildNumber = providers.environmentVariable("BUILD_NUMBER").orNull?.toInt()
if (buildNumber != null) {
    version = if (JenkinsUtils.IS_ON_CI && versionType == "dev") {
        "$versionRoot.0.$buildNumber"
    } else {
        "$versionRoot.$buildNumber"
    }
} else {
    val shortCommit = providers.environmentVariable("GITHUB_SHA").orNull?.lowercase()?.substring(0, 7)
    version = if (shortCommit.isNullOrBlank()) {
        "$versionRoot.SNAPSHOT"
    } else if (isOfficial) {
        "$versionRoot.dev-$shortCommit"
    } else {
        "$versionRoot.unofficial-$shortCommit"
    }
}

val embedResources = configurations.register("embedResources")

val authlibInjectorVersion = "1.2.8"
val authlibInjectorBuildNumber = 56
val authlibInjectorSha256 = "9c7f4343e6c82034958ffb48c14a2cb0c85928be7283103ce17da00c6d5a7b10"
val downloadAuthlibInjector = tasks.register<DownloadDependencyFile>("downloadAuthlibInjector") {
    sha256.set(authlibInjectorSha256)

    val fileName = "authlib-injector-$authlibInjectorVersion.jar"
    cachePath.set("authlib-injector/$fileName")
    setRegionalUrls(
        "https://github.com/yushijinhun/authlib-injector/releases/download/v$authlibInjectorVersion/$fileName",
        "https://bmclapi2.bangbang93.com/mirrors/authlib-injector/artifact/$authlibInjectorBuildNumber/$fileName",
    )
}

val downloadLauncher = tasks.register<DownloadDependencyFile>("downloadLauncher") {
    val releaseVersion = "2026.1.5"
    sha256.set("ed944df28e1d4af9fc61235339a553534438ea6ac4f28e37762d9d1155a54d1c")

    // The 32-bit x86 HMCLauncher.exe can run on Windows x86-64/arm64 platforms through WoW64 and x86 emulation,
    // and it has been specifically adapted internally to select an appropriate Java to launch HMCL based on
    // the system's actual architecture. Therefore, we only need to package a 32-bit x86 HMCLauncher.exe.
    val asset = "v$releaseVersion/HMCLauncher-$releaseVersion-windows-x86.exe"
    cachePath.set("HMCLauncher-rs/$asset")
    setRegionalUrls(
        "https://github.com/HMCL-dev/HMCLauncher-rs/releases/download/$asset",
        "https://cnb.cool/HMCL-dev/HMCLauncher-rs/-/releases/download/$asset",
    )
}

dependencies {
    implementation(project(":HMCLCore"))
    implementation(project(":HMCLBoot"))
    implementation("libs:JFoenix")
    implementation(libs.jwebp)
    implementation(libs.fxsvgimage)
    implementation(libs.java.info)
    implementation(libs.monet.fx)
    implementation(libs.nayuki.qrcodegen)
    implementation(libs.uuid.tools)

    testImplementation(libs.jimfs)

    embedResources(libs.lwjgl.unsafe.agent)
}

tasks.withType<JavaCompile> {
    sourceCompatibility = minimumJavaVersion.toString()
    targetCompatibility = minimumJavaVersion.toString()
}

tasks.checkstyleMain {
    // Third-party code is not checked
    exclude("**/org/jackhuang/hmcl/image/apng/**")
}

val addOpens = listOf(
    "java.base/java.lang",
    "java.base/java.lang.reflect",
    "java.base/jdk.internal.loader",
    "java.prefs/java.util.prefs",
    "javafx.base/com.sun.javafx.binding",
    "javafx.base/com.sun.javafx.event",
    "javafx.base/com.sun.javafx.runtime",
    "javafx.base/javafx.beans.property",
    "javafx.graphics/javafx.css",
    "javafx.graphics/javafx.stage",
    "javafx.graphics/javafx.scene",
    "javafx.graphics/com.sun.glass.ui",
    "javafx.graphics/com.sun.javafx.stage",
    "javafx.graphics/com.sun.javafx.util",
    "javafx.graphics/com.sun.prism",
    "javafx.controls/com.sun.javafx.scene.control",
    "javafx.controls/com.sun.javafx.scene.control.behavior",
    "javafx.graphics/com.sun.javafx.tk.quantum",
    "javafx.controls/javafx.scene.control",
    "javafx.controls/javafx.scene.control.skin",
    "jdk.attach/sun.tools.attach",
)

tasks.compileJava {
    options.compilerArgs.addAll(addOpens.map { "--add-exports=$it=ALL-UNNAMED" })
}

val createPropertiesFile = tasks.register<WriteProperties>("createPropertiesFile") {
    destinationFile.set(layout.buildDirectory.file("hmcl.properties"))
    encoding = "UTF-8"

    property("hmcl.version", project.version.toString())
    property("hmcl.copyright.year", projectCopyrightYear)
    property("hmcl.java.version.minimum", minimumJavaVersion)
    property("hmcl.add-opens", addOpens.joinToString(" "))
    providers.environmentVariable("GITHUB_SHA").orNull?.let { property("hmcl.version.hash", it) }
    property("hmcl.version.type", versionType)
    property("hmcl.microsoft.auth.id", microsoftAuthId)
    property("hmcl.curseforge.apikey", curseForgeApiKey)
    property("hmcl.authlib-injector.version", authlibInjectorVersion)
    property("hmcl.lwjgl-unsafe-agent.version", libs.lwjgl.unsafe.agent.get().version!!)
    property("hmcl.official", providers.of(OfficialBuildValueSource::class) {
        parameters.publicKeyFile.set(layout.projectDirectory.file("src/main/resources/assets/hmcl_signature_publickey.der"))
        parameters.privateKeyLocation.set(providers.environmentVariable("HMCL_SIGNATURE_KEY"))
        // Pin the official public key independently of the replaceable resource file.
        // Under HMCL’s license agreement, you **MUST** change the software name or the version number in
        // a reasonable way to distinguish it from the original version.
        // You may modify this hash if and only if you have changed the software name or version number
        // in accordance with the license requirements.
        parameters.expectedSha256.set("36aadcfde8626b9d4c7a74facb3fdfda47e703c205a673fbe6a56b1d419f8b8e")
    })
}

tasks.jar {
    enabled = false
    dependsOn(tasks.shadowJar)
}

val jarProvider : Provider<File> = tasks.jar.map { it.archiveFile.get().asFile }

tasks.shadowJar {
    dependsOn(createPropertiesFile)

    archiveClassifier.set(null as String?)

    exclude("**/package-info.class")
    exclude("META-INF/maven/**")

    exclude("META-INF/services/javax.imageio.spi.ImageReaderSpi")
    exclude("META-INF/services/javax.imageio.spi.ImageInputStreamSpi")

    listOf(
        "aix-*", "sunos-*", "openbsd-*", "dragonflybsd-*", "freebsd-*", "linux-*",
        "*-ppc", "*-ppc64le", "*-s390x", "*-armel",
    ).forEach { exclude("com/sun/jna/$it/**") }

    minimize {
        exclude(dependency("com[.]github[.]Glavo[.]PureFX:.*:.*"))
        exclude(dependency("com.google.code.gson:.*:.*"))
        exclude(dependency("net.java.dev.jna:jna:.*"))
        exclude(dependency("libs:JFoenix:.*"))
        exclude(project(":HMCLBoot"))
    }

    manifest.attributes(
        "Created-By" to "Copyright(c) 2013-$projectCopyrightYear The HMCL Authors",
        "Implementation-Version" to project.version.toString(),
        "Main-Class" to "org.jackhuang.hmcl.Main",
        "Multi-Release" to "true",
        "Add-Opens" to addOpens.joinToString(" "),
        "Enable-Native-Access" to "ALL-UNNAMED",
        "Enable-Final-Field-Mutation" to "ALL-UNNAMED",
    )

    val jarFileProvider = jarProvider
    val keyLocationProvider = providers.environmentVariable("HMCL_SIGNATURE_KEY")

    doLast {
        val keyLocation = keyLocationProvider.orNull
        if (keyLocation != null) {
            attachSignature(jarFileProvider.get(), keyLocation)
        } else {
            logger.warn("Missing signature key")
        }
        createChecksum(jarFileProvider.get())
    }
}

tasks.processResources {
    dependsOn(upsideDownTranslate)
    dependsOn(createLocaleNamesResourceBundle)
    dependsOn(createLanguageList)
    dependsOn(validateTerracottaConfig)

    into("assets/") {
        from(createPropertiesFile.flatMap { it.destinationFile })
        from(downloadAuthlibInjector.flatMap { it.outputFile })
        from(embedResources)
        val launcher = if (launcherExe.isBlank()) {
            downloadLauncher.flatMap { it.outputFile }
        } else {
            file(launcherExe).also {
                require(it.isFile) { "HMCL_LAUNCHER_EXE is not a file: $it" }
            }
        }
        from(launcher) { rename { "HMCLauncher.exe" } }
    }

    into("assets/lang") {
        from(createLanguageList.map { it.outputFile })
        from(upsideDownTranslate.map { it.outputFile })
        from(createLocaleNamesResourceBundle.map { it.outputDirectory })
    }
}

val makeExecutables = tasks.register("makeExecutables") {
    val extensions = listOf("exe", "sh")

    dependsOn(tasks.jar)

    inputs.file(jarProvider)
    outputs.files(extensions.map { ext -> jarProvider.map { resolveArtifactFile(it, ext) }})

    val jarFileProvider = jarProvider

    doLast {
        val jar = jarFileProvider.get()
        val jarContent = jar.readBytes()

        ZipFile(jar).use { zipFile ->
            for (extension in extensions) {
                val output = resolveArtifactFile(jar, extension)
                val entry = zipFile.getEntry("assets/HMCLauncher.$extension")
                    ?: throw GradleException("HMCLauncher.$extension not found")

                output.outputStream().use { outputStream ->
                    zipFile.getInputStream(entry).use { it.copyTo(outputStream) }
                    outputStream.write(jarContent)
                }

                createChecksum(output)
            }
        }
    }
}

val makeDeb = tasks.register("makeDeb", CreateDeb::class) {
    dependsOn(makeExecutables)

    val debProvider = jarProvider.map { resolveArtifactFile(it, "deb") }

    val debChannel = when (versionType) {
        "stable" -> ReleaseType.STABLE
        "dev" -> ReleaseType.DEVELOPMENT
        else -> ReleaseType.NIGHTLY
    }

    version.set(project.version.toString())
    releaseType.set(debChannel)
    launcherClassName.set("org.jackhuang.hmcl.Launcher")
    appShFile.set(layout.file(jarProvider.map { resolveArtifactFile(it, "sh") }))
    iconFile.set(layout.projectDirectory.file("image/hmcl.png"))
    outputFile.set(layout.file(debProvider))

    doLast {
        createChecksum(debProvider.get())
    }
}

val makeRpm = tasks.register("makeRpm", CreateRpm::class) {
    dependsOn(makeExecutables)

    val rpmProvider = jarProvider.map { resolveArtifactFile(it, "rpm") }
    val rpmBuildTimestamp = providers.environmentVariable("SOURCE_DATE_EPOCH").map { it.toLong() }

    val rpmChannel = when (versionType) {
        "stable" -> ReleaseType.STABLE
        "dev" -> ReleaseType.DEVELOPMENT
        else -> ReleaseType.NIGHTLY
    }

    version.set(project.version.toString())
    releaseType.set(rpmChannel)
    launcherClassName.set("org.jackhuang.hmcl.Launcher")
    buildTimestamp.set(rpmBuildTimestamp)
    appShFile.set(layout.file(jarProvider.map { resolveArtifactFile(it, "sh") }))
    iconFile.set(layout.projectDirectory.file("image/hmcl.png"))
    outputFile.set(layout.file(rpmProvider))

    doLast {
        createChecksum(rpmProvider.get())
    }
}

tasks.build {
    dependsOn(makeExecutables)
    dependsOn(makeDeb)
    dependsOn(makeRpm)
}

fun parseToolOptions(options: String?): MutableList<String> {
    if (options == null)
        return mutableListOf()

    val builder = StringBuilder()
    val result = mutableListOf<String>()

    var offset = 0

    loop@ while (offset < options.length) {
        val ch = options[offset]
        if (Character.isWhitespace(ch)) {
            if (builder.isNotEmpty()) {
                result += builder.toString()
                builder.clear()
            }

            while (offset < options.length && Character.isWhitespace(options[offset])) {
                offset++
            }

            continue@loop
        }

        if (ch == '\'' || ch == '"') {
            offset++

            while (offset < options.length) {
                val ch2 = options[offset++]
                if (ch2 != ch) {
                    builder.append(ch2)
                } else {
                    continue@loop
                }
            }

            throw GradleException("Unmatched quote in $options")
        }

        builder.append(ch)
        offset++
    }

    if (builder.isNotEmpty()) {
        result += builder.toString()
    }

    return result
}

// Tests use the same reflective access as the packaged application.
tasks.withType<Test> {
    jvmArgs(addOpens.map { "--add-opens=$it=ALL-UNNAMED" })
}

// For IntelliJ IDEA
tasks.withType<JavaExec> {
    if (name != "run") {
        jvmArgs(addOpens.map { "--add-opens=$it=ALL-UNNAMED" })
//        if (javaVersion >= JavaVersion.VERSION_24) {
//            jvmArgs("--enable-native-access=ALL-UNNAMED")
//        }
    }
}

tasks.register<JavaExec>("run") {
    dependsOn(tasks.jar)

    group = "application"

    classpath = files(jarProvider)
    workingDir = rootProject.rootDir

    val vmOptions = parseToolOptions(providers.environmentVariable("HMCL_JAVA_OPTS").getOrElse("-Xmx1g"))
    if (vmOptions.none { it.startsWith("-Dhmcl.offline.auth.restricted=") })
        vmOptions += "-Dhmcl.offline.auth.restricted=false"

    jvmArgs(vmOptions)

    val hmclJavaHome = providers.environmentVariable("HMCL_JAVA_HOME").orNull
    if (hmclJavaHome != null) {
        executable(
            file(hmclJavaHome).resolve("bin")
                .resolve(if (providers.systemProperty("os.name").orNull?.lowercase()?.startsWith("windows") ?: false) "java.exe" else "java")
        )
    }
    val javaHomeProvider = providers.systemProperty("java.home")

    doFirst {
        logger.quiet("HMCL_JAVA_OPTS: {}", vmOptions)
        logger.quiet("HMCL_JAVA_HOME: {}", hmclJavaHome ?: javaHomeProvider.orNull)
    }
}

// terracotta

val terracottaConfigFile = layout.projectDirectory.file("src/main/resources/assets/terracotta.json")

val upgradeTerracottaConfig = tasks.register<TerracottaConfigUpgradeTask>("upgradeTerracottaConfig") {
    version = libs.versions.terracotta
    configFile = terracottaConfigFile

    classifiers = listOf(
        "windows-x86_64", "windows-arm64",
        "macos-x86_64", "macos-arm64",
        "linux-x86_64", "linux-arm64", "linux-loongarch64", "linux-riscv64",
        "freebsd-x86_64"
    )

    downloadURL = $$"https://github.com/burningtnt/Terracotta/releases/download/v${version}/terracotta-${version}-${classifier}-pkg.tar.gz"

    templateFile = layout.projectDirectory.file("terracotta-template.json")
}

val validateTerracottaConfig = tasks.register<TerracottaConfigValidateTask>("validateTerracottaConfig") {
    version = libs.versions.terracotta
    configFile = terracottaConfigFile
    upgradeTaskPath = upgradeTerracottaConfig.map { it.path }
}

// Check Translations

tasks.register<CheckTranslations>("checkTranslations") {
    group = "localization"
    
    val dir = layout.projectDirectory.dir("src/main/resources/assets/lang")

    englishFile.set(dir.file("I18N.properties"))
    simplifiedChineseFile.set(dir.file("I18N_zh_Hans.properties"))
    traditionalChineseFile.set(dir.file("I18N_zh_Hant.properties"))
    classicalChineseFile.set(dir.file("I18N_lzh.properties"))
}

// l10n

tasks.register<SyncTranslations>("syncTranslations") {
    group = "localization"
    description = "Synchronizes translation keys and blank lines with I18N.properties."

    val dir = layout.projectDirectory.dir("src/main/resources/assets/lang")
    sourceFile.set(dir.file("I18N.properties"))
    translationFiles.from(fileTree(dir) { include("I18N_*.properties") })
}

tasks.register<CheckSyncTranslations>("checkSyncTranslations") {
    group = "localization"
    description = "Checks that translation files are synchronized with I18N.properties."

    val dir = layout.projectDirectory.dir("src/main/resources/assets/lang")
    sourceFile.set(dir.file("I18N.properties"))
    translationFiles.from(fileTree(dir) { include("I18N_*.properties") })
}

val generatedDir = layout.buildDirectory.dir("generated")

val upsideDownTranslate = tasks.register<UpsideDownTranslate>("upsideDownTranslate") {
    group = "localization"
    
    inputFile.set(layout.projectDirectory.file("src/main/resources/assets/lang/I18N.properties"))
    outputFile.set(generatedDir.map { it.file("generated/i18n/I18N_en_Qabs.properties") })
}

val createLanguageList = tasks.register<CreateLanguageList>("createLanguageList") {
    group = "localization"
    
    resourceBundleDir.set(layout.projectDirectory.dir("src/main/resources/assets/lang"))
    resourceBundleBaseName.set("I18N")
    additionalLanguages.set(listOf("en-Qabs"))
    outputFile.set(generatedDir.map { it.file("languages.json") })
}

val createLocaleNamesResourceBundle = tasks.register<CreateLocaleNamesResourceBundle>("createLocaleNamesResourceBundle") {
    group = "localization"
    
    dependsOn(createLanguageList)

    languagesFile.set(createLanguageList.flatMap { it.outputFile })
    outputDirectory.set(generatedDir.map { it.dir("generated/LocaleNames") })
}

// mcmod data

tasks.register<FormatJsonFile>("formatModJson") {
    file.set(layout.projectDirectory.file("mod.json"))
}

tasks.register<FormatJsonFile>("formatModpackJson") {
    file.set(layout.projectDirectory.file("modpack.json"))
}

tasks.register<UpdateAddonProjectInfos>("updateModProjectInfos") {
    inputFile.set(layout.projectDirectory.file("mod.json"))
    outputFile.set(layout.projectDirectory.file("src/main/resources/assets/addon/mod.csv"))
    projectType.set(UpdateAddonProjectInfos.AddonProjectType.MOD)
    copyrightYear.set(projectCopyrightYear)
}

tasks.register<UpdateAddonProjectInfos>("updateModpackProjectInfos") {
    inputFile.set(layout.projectDirectory.file("modpack.json"))
    outputFile.set(layout.projectDirectory.file("src/main/resources/assets/addon/modpack.csv"))
    projectType.set(UpdateAddonProjectInfos.AddonProjectType.MODPACK)
    copyrightYear.set(projectCopyrightYear)
}
