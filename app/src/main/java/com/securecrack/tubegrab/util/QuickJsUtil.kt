package com.securecrack.tubegrab.util

import android.content.Context
import android.os.Build
import com.securecrack.tubegrab.App
import java.io.File

/**
 * Extracts the bundled QuickJS-ng runtime into app storage and returns an executable launcher for
 * it.
 *
 * yt-dlp needs a JavaScript runtime to solve YouTube's player challenges (EJS). Without one it
 * falls back to the JS-less visionos client, whose media URLs frequently fail with HTTP 403.
 */
object QuickJsUtil {
    private const val ASSET_DIR = "qjs"
    private const val VERSION = "quickjs-ng-0.19.0"
    private val SUPPORTED_ABIS = listOf("arm64-v8a", "x86_64", "armeabi-v7a", "x86")

    @Volatile private var runtimePath: String? = null

    @Synchronized
    fun getRuntimePath(context: Context = App.context): String? {
        runtimePath?.let { path -> if (File(path).canExecute()) return path }
        return runCatching { extract(context) }
            .onFailure { it.printStackTrace() }
            .getOrNull()
            ?.also { runtimePath = it }
    }

    private fun extract(context: Context): String? {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in SUPPORTED_ABIS } ?: return null
        val root = File(context.filesDir, "quickjs")
        val dir = File(root, "$VERSION/$abi")
        if (!dir.exists() && !dir.mkdirs()) return null

        val binary = File(dir, "qjs-bin")
        val library = File(dir, "libqjs.so")
        copyAsset(context, "$ASSET_DIR/$abi/qjs", binary)
        copyAsset(context, "$ASSET_DIR/$abi/libqjs.so", library)
        binary.setExecutable(true, false)
        library.setExecutable(true, false)

        // qjs links against libqjs.so; make sure the dynamic linker finds it next to the binary.
        val launcher = File(dir, "qjs")
        launcher.writeText(
            "#!/system/bin/sh\n" +
                "DIR=\"\${0%/*}\"\n" +
                "LD_LIBRARY_PATH=\"\$DIR:\$LD_LIBRARY_PATH\"\n" +
                "export LD_LIBRARY_PATH\n" +
                "exec \"\$DIR/qjs-bin\" \"\$@\"\n",
        )
        launcher.setExecutable(true, false)
        if (!launcher.canExecute()) return null
        root.listFiles()?.filter { it.name != VERSION }?.forEach { it.deleteRecursively() }
        return launcher.absolutePath
    }

    private fun copyAsset(context: Context, assetPath: String, target: File) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        context.assets.open(assetPath).use { input ->
            temp.outputStream().use { output -> input.copyTo(output) }
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}
