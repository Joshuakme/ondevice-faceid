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
    }
}
rootProject.name = "OnDeviceFaceID"
include(":app")
include(":faceid-sdk")
// Local-only JNI practice lab: included only when the folder is present (not published).
if (file("jni-lab").exists()) include(":jni-lab")
