pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Maven Central + the Plugin Portal first: these are authoritative and
        // reliable from GitHub Actions runners.
        mavenCentral()
        gradlePluginPortal()
        // Mirror fallbacks for rate-limited / geo-restricted environments
        // (Maven Central 429s some CI egress ranges; Aliyun serves the same
        // artifacts). Order only matters when an earlier repo is unreachable.
        maven("https://maven.aliyun.com/repository/gradle-plugin") {
            name = "AliyunPlugins"
        }
        maven("https://maven.aliyun.com/repository/public") {
            name = "Aliyun"
        }
        maven("https://repo.huaweicloud.com/repository/maven/") {
            name = "HuaweiCloud"
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://maven.aliyun.com/repository/public") {
            name = "Aliyun"
        }
        maven("https://repo.huaweicloud.com/repository/maven/") {
            name = "HuaweiCloud"
        }
    }
}

rootProject.name = "fl-autopilot"
include(":app")
