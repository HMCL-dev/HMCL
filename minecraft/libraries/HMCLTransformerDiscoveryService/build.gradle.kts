import org.jackhuang.hmcl.gradle.utils.PropertiesUtils

val projectConfig = PropertiesUtils.load(providers.fileContents(rootProject.layout.projectDirectory.file("config/project.properties")))
val copyrightYear = projectConfig.getProperty("copyrightYear").toInt()

version = "1.0"

dependencies {
    compileOnly(files("lib/modlauncher-4.1.0.jar"))
}

tasks.compileJava {
    sourceCompatibility = "1.8"
    targetCompatibility = "1.8"
}

tasks.jar {
    manifest {
        attributes(
            "Created-By" to "Copyright(c) 2013-$copyrightYear The HMCL Authors",
            "Implementation-Version" to project.version
        )
    }
}
