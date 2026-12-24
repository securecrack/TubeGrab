package com.securecrack.tubegrab.util

import android.content.Context
import java.io.File

/**
 * Installs a Python `sitecustomize` shim for the bundled yt-dlp runtime.
 *
 * On older Android releases emulated storage (FUSE/sdcardfs) rejects chmod with EPERM. yt-dlp
 * moves finished files out of its temporary directory with `shutil.move`, which copies to the
 * destination via `shutil.copy2` -> `shutil.copystat`; the failing chmod aborts the move after the
 * copy, leaving the file behind in internal storage and reporting "Operation not permitted".
 * Ignoring metadata permission errors lets the move complete and delete the temporary file.
 */
object YtDlpCompat {
    private const val SITE_CUSTOMIZE = "sitecustomize.py"

    fun install(context: Context) {
        runCatching {
            val pythonLibDir =
                File(context.noBackupFilesDir, "youtubedl-android/packages/python/usr/lib")
            val sitePackages =
                pythonLibDir
                    .listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("python3") }
                    ?.map { File(it, "site-packages") }
                    ?.firstOrNull { it.isDirectory } ?: return
            val target = File(sitePackages, SITE_CUSTOMIZE)
            if (!target.exists() || target.readText() != SHIM) {
                target.writeText(SHIM)
            }
        }.onFailure { it.printStackTrace() }
    }

    private val SHIM =
        """
        # TubeGrab: Android external storage (FUSE/sdcardfs) rejects chmod with EPERM on
        # older releases, which made yt-dlp's cross-volume move fail after copying.
        import errno
        import shutil

        _orig_copystat = shutil.copystat

        def _copystat(src, dst, *, follow_symlinks=True):
            try:
                return _orig_copystat(src, dst, follow_symlinks=follow_symlinks)
            except OSError as e:
                if e.errno not in (errno.EPERM, errno.EACCES, errno.ENOTSUP, errno.EINVAL):
                    raise

        shutil.copystat = _copystat
        """
            .trimIndent() + "\n"
}
