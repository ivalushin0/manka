package app.manka.core

import android.content.Context
import java.io.File

/**
 * The Android side of the hostlist check: where the report is stored and how the lists are read
 * from the module folder.
 *
 * The logic itself lives in [HostlistCheck] and stays free of Android classes, so it can be tested
 * on a plain JVM.
 */
object HostlistCheckStore {

    /** The results folder of the app: `files/results`. */
    fun resultsDir(context: Context): File = File(context.filesDir, "results").apply { mkdirs() }

    /** The report file: `files/results/hostlist-check.json`. */
    fun reportFile(context: Context): File = HostlistCheckFile.file(resultsDir(context))

    /** Writes the report, replacing the previous one. */
    fun save(context: Context, report: HostlistCheckReport): File =
        HostlistCheckFile.save(resultsDir(context), report)

    /** Reads the stored report, null when there is none. */
    fun load(context: Context): HostlistCheckReport? = HostlistCheckFile.load(resultsDir(context))
}

/**
 * A hostlist source that reads the lists of the module folder through `su`: the folder
 * `/data/adb/manka/lists` belongs to root, the app cannot open it directly.
 *
 * The caller decides which files make up the effective hostlist.
 */
class RootHostlistSource(
    private val effectiveFile: String,
    private val excludeFile: String = Paths.EXCLUDE_LIST,
) : HostlistSource {
    override suspend fun effectiveText(): String = read(effectiveFile)

    override suspend fun excludeText(): String = read(excludeFile)

    private suspend fun read(path: String): String =
        Root.exec("cat ${Root.q(path)} 2>/dev/null", 20).out
}

/**
 * Android module has no single effective-hostlist.txt: the flat module keeps the kit lists and
 * per-service generated lists in /data/adb/manka/lists. Prefer a real effective list when present,
 * otherwise combine every *.txt there except the exclusion list. The checker de-duplicates them.
 */
class ModuleHostlistSource : HostlistSource {
    override suspend fun effectiveText(): String = Root.exec(
        "cd ${Root.q(Paths.LISTS)} 2>/dev/null || exit 0; " +
            "if [ -s effective-hostlist.txt ]; then cat effective-hostlist.txt; exit 0; fi; " +
            "for f in *.txt; do [ -f \"\$f\" ] || continue; " +
            "case \"\$f\" in manka-exclude.txt) continue;; esac; cat \"\$f\"; echo; done",
        25,
    ).out

    override suspend fun excludeText(): String = Root.exec("cat ${Root.q(Paths.EXCLUDE_LIST)} 2>/dev/null", 20).out
}
