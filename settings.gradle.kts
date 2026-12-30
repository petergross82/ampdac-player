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

// DefaultAudioSink changes the first 20 ms of every PCM stream, upstream of
// AudioOutput.write(). Opt out only for our direct USB output. Keep this
// small overlay reproducible on a clean checkout of the pinned Media3 tree.
val audioSink = file("media3/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/audio/DefaultAudioSink.java")
val originalRamp = """  private ByteBuffer maybeRampUpVolume(ByteBuffer buffer) {
    if (!configuration.isPcm()) {"""
val usbAwareRamp = """  /** A direct output that requires unmodified PCM from the first frame. */
  public interface BitPerfectOutput {}

  private ByteBuffer maybeRampUpVolume(ByteBuffer buffer) {
    if (audioOutput instanceof BitPerfectOutput || !configuration.isPcm()) {"""
val sinkSource = audioSink.readText()
if (usbAwareRamp !in sinkSource) {
    check(originalRamp in sinkSource) { "Review Media3's PCM startup ramp before building" }
    audioSink.writeText(sinkSource.replace(originalRamp, usbAwareRamp))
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
