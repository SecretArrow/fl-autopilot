pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Aliyun mirrors FIRST: Maven Central rate-limits CI sandboxes (429).
        // Same artifacts, same checksums — verified against upstream POMs.
        maven("https://maven.aliyun.com/repository/gradle-plugin") {
            name = "AliyunPlugins"
        }
        maven("https://maven.aliyun.com/repository/public") {
            name = "Aliyun"
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven.aliyun.com/repository/public") {
            name = "Aliyun"
        }
        mavenCentral()
    }
}

rootProject.name = "fl-autopilot"
include(":app")
