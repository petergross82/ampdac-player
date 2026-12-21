@file:Suppress("UnstableApiUsage")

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
        maven("https://jitpack.io") {
            content {
                includeGroup("com.github.philburk")
            }
        }
    }
}

rootProject.name = "Gramophone"

// The music-focus change lives in this repo. A fresh clone checks out the
// upstream media3 commit, then this copy puts the patched file in place.
val mediaFocus = file("overlay/media3/libraries/common/src/main/java/androidx/media3/common/audio/AudioFocusManager.java")
val mediaFocusDest = file("media3/libraries/common/src/main/java/androidx/media3/common/audio/AudioFocusManager.java")
if (mediaFocus.isFile) {
    mediaFocusDest.parentFile.mkdirs()
    mediaFocus.copyTo(mediaFocusDest, overwrite = true)
}

includeBuild(file("media3").toPath().toRealPath().toAbsolutePath().toString()) {
    dependencySubstitution {
        substitute(module("androidx.media3:media3-common")).using(project(":lib-common"))
        substitute(module("androidx.media3:media3-common-ktx")).using(project(":lib-common-ktx"))
        substitute(module("androidx.media3:media3-exoplayer")).using(project(":lib-exoplayer"))
        substitute(module("androidx.media3:media3-exoplayer-midi")).using(project(":lib-decoder-midi"))
        substitute(module("androidx.media3:media3-decoder-flac")).using(project(":lib-decoder-flac"))
        substitute(module("androidx.media3:media3-session")).using(project(":lib-session"))
    }
}

include(":misc:audiofxstub")
include(":misc:audiofxstub2")
include(":misc:audiofxfwd")
include(":misc:alacdecoder")
include(":hificore")
include(":app")
include(":baselineprofile")
