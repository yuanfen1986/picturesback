pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Xposed API 依赖仓库（de.robv.android.xposed:api:82）
        maven("https://api.xposed.info/")
    }
}

rootProject.name = "PhotoBackupXposed"
include(":app")
