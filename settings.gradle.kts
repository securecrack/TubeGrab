pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version("0.4.0")
}

// FFmpeg 0.18.1 payload with 16 KB page-size aligned libwebp libraries.
// The patched AAR is published as a release asset (see tools/patch_ffmpeg_16kb.py)
// and staged into a small local Maven repository so Gradle resolves it before
// the upstream artifact from Google/Maven Central.
val patchedFfmpegVersion = "0.18.1"
val patchedFfmpegSha256 = "be0f27168b653cd663252ce266d2d23ba9f90400d3b11bf9f7859e9d35e0b9ad"
val patchedFfmpegUrl =
    "https://github.com/securecrack/TubeGrab/releases/download/deps-ffmpeg-0.18.1-16kb/ffmpeg-0.18.1-16kb.aar"
val patchedMavenDir = rootDir.resolve("gradle/patched-maven")
val patchedFfmpegDir =
    patchedMavenDir.resolve("io/github/junkfood02/youtubedl-android/ffmpeg/$patchedFfmpegVersion")
val patchedFfmpegAar = patchedFfmpegDir.resolve("ffmpeg-$patchedFfmpegVersion.aar")
val patchedFfmpegPom = patchedFfmpegDir.resolve("ffmpeg-$patchedFfmpegVersion.pom")

fun sha256(file: java.io.File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

if (!patchedFfmpegAar.exists() || sha256(patchedFfmpegAar) != patchedFfmpegSha256) {
    patchedFfmpegDir.mkdirs()
    logger.lifecycle("Downloading patched FFmpeg AAR (16 KB page aligned) from $patchedFfmpegUrl")
    val tmp = patchedFfmpegDir.resolve("ffmpeg-$patchedFfmpegVersion.aar.tmp")
    java.net.URI(patchedFfmpegUrl).toURL().openStream().use { input ->
        tmp.outputStream().use { output -> input.copyTo(output) }
    }
    val actual = sha256(tmp)
    if (actual != patchedFfmpegSha256) {
        tmp.delete()
        throw GradleException("Patched FFmpeg AAR checksum mismatch: $actual")
    }
    tmp.renameTo(patchedFfmpegAar)
}
patchedFfmpegPom.writeText(
    """
    <?xml version="1.0" encoding="UTF-8"?>
    <project xmlns="http://maven.apache.org/POM/4.0.0">
      <modelVersion>4.0.0</modelVersion>
      <groupId>io.github.junkfood02.youtubedl-android</groupId>
      <artifactId>ffmpeg</artifactId>
      <version>$patchedFfmpegVersion</version>
      <packaging>aar</packaging>
      <name>youtubedl-android</name>
      <description>youtube-dl for Android (16 KB page aligned FFmpeg payload)</description>
      <dependencies>
        <dependency>
          <groupId>org.jetbrains.kotlin</groupId>
          <artifactId>kotlin-stdlib-jdk8</artifactId>
          <version>1.7.22</version>
          <scope>compile</scope>
        </dependency>
        <dependency>
          <groupId>io.github.junkfood02.youtubedl-android</groupId>
          <artifactId>common</artifactId>
          <version>0.18.1</version>
          <scope>runtime</scope>
        </dependency>
        <dependency>
          <groupId>androidx.core</groupId>
          <artifactId>core-ktx</artifactId>
          <version>1.8.0</version>
          <scope>runtime</scope>
        </dependency>
        <dependency>
          <groupId>androidx.appcompat</groupId>
          <artifactId>appcompat</artifactId>
          <version>1.4.2</version>
          <scope>runtime</scope>
        </dependency>
        <dependency>
          <groupId>commons-io</groupId>
          <artifactId>commons-io</artifactId>
          <version>2.5</version>
          <scope>runtime</scope>
        </dependency>
      </dependencies>
    </project>
    """.trimIndent(),
)

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri(patchedMavenDir) }
        google()
        mavenCentral()
        mavenLocal()
    }
}
rootProject.name = "TubeGrab"
include (":app")
include(":color")
