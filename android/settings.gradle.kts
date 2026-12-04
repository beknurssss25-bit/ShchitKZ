pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        // 2.5.7: onnxruntime (MIT) лежит в проекте (android/localrepo), чтобы сборка шла без интернета
        maven { url = uri("${rootDir}/localrepo") }
    }
}
rootProject.name = "ShieldKZ"
include(":app")
