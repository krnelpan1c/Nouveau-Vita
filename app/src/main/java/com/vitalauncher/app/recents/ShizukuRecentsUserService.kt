package com.vitalauncher.app.recents

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.Process
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Lightweight Shizuku UserService running with shell (UID 2000) privileges to inspect Android's
 * live Recents task list. Only ever bound if the user has already
 * authorized this app in Shizuku Manager — no runtime prompt is ever shown.
 */
@Keep
class ShizukuRecentsUserService : IRecentsService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    /** Null means the query failed, as opposed to there being no recent tasks. */
    override fun getRecentPackages(maxCount: Int): List<String>? {
        val limit = maxCount.coerceIn(1, 32)
        val tasks = runCatching { queryRecentTasks() }.getOrDefault(emptyList())
        if (tasks.isNotEmpty()) return tasks.map { it.packageName }.distinct().take(limit)
        // Either nothing is open or the direct query doesn't work here. The dump can tell which.
        return try {
            val result = run("dumpsys", "activity", "recents")
            // The dump's title line is there even when no tasks are.
            val valid = result.exitCode == 0 && result.output.contains("recent tasks", ignoreCase = true)
            if (valid) parseRecentPackages(result.output, limit) else null
        } catch (_: Throwable) {
            null
        }
    }

    /** Does what swiping the app away in Android's own recents does. Unlike a force-stop, that
     * doesn't cancel its alarms or keep it from starting again by itself. */
    override fun closeApp(packageName: String): Boolean {
        if (!PACKAGE_NAME_REGEX.matches(packageName)) return false
        val tasks = runCatching { queryRecentTasks() }.getOrDefault(emptyList())
        val taskIds = if (tasks.isNotEmpty()) {
            tasks.filter { it.packageName == packageName }.map { it.id }
        } else {
            val dumped = mutableMapOf<String, MutableList<Int>>()
            runCatching {
                parseRecentPackages(run("dumpsys", "activity", "recents").output, Int.MAX_VALUE, dumped)
            }
            dumped[packageName].orEmpty()
        }
        return taskIds.map(::removeTask).any { it }
    }

    private class RecentTask(val id: Int, val packageName: String)

    /** Calls the system's task manager the way its own Recents screen does; the shell user may. */
    private fun callTaskManager(method: String, vararg args: Int): Any? {
        val (service, type) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "activity_task" to "android.app.IActivityTaskManager"
        } else {
            "activity" to "android.app.IActivityManager"
        }
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, service)
        val manager = Class.forName("$type\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val types = Array<Class<*>>(args.size) { Int::class.javaPrimitiveType!! }
        return Class.forName(type).getMethod(method, *types).invoke(manager, *args.toTypedArray())
    }

    /** Recent tasks, latest first. Much lighter on the system than a dump, which holds up every window
     * change on the device for as long as it takes to print. */
    private fun queryRecentTasks(): List<RecentTask> {
        val userId = Process.myUid() / UIDS_PER_USER
        val slice = callTaskManager("getRecentTasks", MAX_TASKS, RECENT_IGNORE_UNAVAILABLE, userId)
            ?: return emptyList()
        val list = slice.javaClass.getMethod("getList").apply { isAccessible = true }.invoke(slice) as List<*>
        return list.filterIsInstance<ActivityManager.RecentTaskInfo>().mapNotNull { info ->
            val intent = info.baseIntent
            if (intent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS != 0) return@mapNotNull null
            val component = intent.component ?: info.baseActivity ?: return@mapNotNull null
            @Suppress("DEPRECATION")
            val id = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.taskId else info.persistentId
            RecentTask(id, component.packageName)
        }
    }

    private fun removeTask(taskId: Int): Boolean {
        if (runCatching { callTaskManager("removeTask", taskId) }.getOrNull() == true) return true
        // From Android 12 the shell command takes a task ID; before that it meant something else.
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { run("am", "stack", "remove", taskId.toString()).exitCode == 0 }.getOrDefault(false)
    }

    private class CommandResult(val exitCode: Int, val output: String)

    private fun run(vararg command: String): CommandResult {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        // Ending the process also ends the read below.
        Thread {
            if (!process.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        }.apply { isDaemon = true }.start()
        return try {
            val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
            CommandResult(process.waitFor(), output)
        } finally {
            runCatching { process.destroy() }
        }
    }

    companion object {
        private const val COMMAND_TIMEOUT_MS = 3000L
        private const val MAX_TASKS = 64
        private const val UIDS_PER_USER = 100_000
        private const val RECENT_IGNORE_UNAVAILABLE = 2 // ActivityManager's own constant is deprecated.
        private val PACKAGE_NAME_REGEX = Regex("""[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*""")
        private val TASK_ID_REGEX = Regex("""^Task(?:Record)?\{\S+\s+#(\d+)""")
        private val RECENT_HEADER_REGEX = Regex("""^\s*\*\s*Recent\s+#\d+:\s*(.+)$""")
        private val ACTIVITY_COMPONENT_REGEX = Regex("""(?:mActivityComponent|realActivity)=([A-Za-z0-9_.]+)/""")
        private val CMP_REGEX = Regex("""\bcmp=([A-Za-z0-9_.]+)/""")
        private val INTENT_COMP_REGEX = Regex("""\bI=([A-Za-z0-9_.]+)/""")
        private val AFFINITY_REGEX = Regex("""\bA=(?:\d+:)?([A-Za-z0-9_.]+)""")
        private val INTENT_FLAGS_REGEX = Regex("""\bflg=0x([0-9a-fA-F]+)""")

        /**
         * Parses `dumpsys activity recents` output and returns package names in MRU order from the
         * live `Recent tasks:` section. Tasks swiped away or cleared from Android Recents no longer
         * appear in this section, and tasks marked `inRecents=false` or carrying
         * `FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS` are ignored. When given, [taskIds] collects the
         * listed task IDs of each package.
         */
        internal fun parseRecentPackages(
            dump: String,
            maxCount: Int,
            taskIds: MutableMap<String, MutableList<Int>>? = null,
        ): List<String> {
            val result = LinkedHashSet<String>()
            val lines = dump.lineSequence().iterator()

            var inRecentSection = false
            var sawAnyTask = false
            var currentHeader: String? = null
            var currentDetailPkg: String? = null
            var currentSkip = false

            fun flushCurrent() {
                val header = currentHeader ?: return
                if (!currentSkip) {
                    val pkg = currentDetailPkg ?: extractPackageFromHeader(header)
                    if (!pkg.isNullOrEmpty()) {
                        result.add(pkg)
                        TASK_ID_REGEX.find(header)?.groupValues?.get(1)?.toIntOrNull()?.let {
                            taskIds?.getOrPut(pkg) { mutableListOf() }?.add(it)
                        }
                    }
                }
                currentHeader = null
                currentDetailPkg = null
                currentSkip = false
            }

            while (lines.hasNext() && result.size < maxCount) {
                val line = lines.next()
                val trimmed = line.trim()

                if (!inRecentSection) {
                    if (trimmed.equals("Recent tasks:", ignoreCase = true) ||
                        trimmed.startsWith("Recent tasks:", ignoreCase = true)
                    ) {
                        inRecentSection = true
                    }
                    continue
                }

                // A new top-level section unconditionally ends the live "Recent tasks:" block,
                // even when all non-home tasks were cleared and [result] is still empty.
                if (trimmed.startsWith("Visible recent tasks", ignoreCase = true) ||
                    trimmed.startsWith("Raw recent tasks", ignoreCase = true) ||
                    trimmed.startsWith("Persisted", ignoreCase = true) ||
                    (trimmed.isEmpty() && sawAnyTask)
                ) {
                    flushCurrent()
                    break
                }
                if (trimmed.isEmpty()) continue

                val headerMatch = RECENT_HEADER_REGEX.find(line)
                if (headerMatch != null) {
                    flushCurrent()
                    if (result.size >= maxCount) break
                    sawAnyTask = true
                    val header = headerMatch.groupValues[1]
                    currentHeader = header
                    currentDetailPkg = null
                    currentSkip = shouldSkipTaskHeader(header)
                    continue
                }

                if (currentHeader != null && !currentSkip) {
                    if (trimmed.contains("inRecents=false") || trimmed.contains("isAvailable=false")) {
                        currentSkip = true
                        continue
                    }
                    if (trimmed.startsWith("intent=")) {
                        val flagsHex = INTENT_FLAGS_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
                        val flags = flagsHex?.toLongOrNull(16) ?: 0L
                        if ((flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS.toLong()) != 0L) {
                            currentSkip = true
                            continue
                        }
                    }
                    if (currentDetailPkg == null) {
                        val compMatch = ACTIVITY_COMPONENT_REGEX.find(line)
                        if (compMatch != null) {
                            currentDetailPkg = compMatch.groupValues[1]
                        } else {
                            val cmpMatch = CMP_REGEX.find(line)
                            if (cmpMatch != null) {
                                currentDetailPkg = cmpMatch.groupValues[1]
                            }
                        }
                    }
                }
            }
            flushCurrent()
            return result.take(maxCount)
        }

        private fun shouldSkipTaskHeader(header: String): Boolean {
            return header.contains("type=home") ||
                header.contains("type=recents") ||
                header.contains("type=assistant") ||
                header.contains("type=dream")
        }

        private fun extractPackageFromHeader(header: String): String? {
            INTENT_COMP_REGEX.find(header)?.groupValues?.getOrNull(1)?.let { return it }
            ACTIVITY_COMPONENT_REGEX.find(header)?.groupValues?.getOrNull(1)?.let { return it }
            CMP_REGEX.find(header)?.groupValues?.getOrNull(1)?.let { return it }
            AFFINITY_REGEX.find(header)?.groupValues?.getOrNull(1)?.let { return it }
            return null
        }
    }
}
