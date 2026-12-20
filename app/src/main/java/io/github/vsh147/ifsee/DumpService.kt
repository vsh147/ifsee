package io.github.vsh147.ifsee

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.github.vsh147.ifsee.model.MatchMode
import io.github.vsh147.ifsee.model.MatchOp
import io.github.vsh147.ifsee.model.Matcher
import io.github.vsh147.ifsee.model.MatcherField
import io.github.vsh147.ifsee.model.Rule
import io.github.vsh147.ifsee.model.RuleValidator
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class DumpService : AccessibilityService() {

    private data class CompiledMatcher(val matcher: Matcher, val regex: Regex?)
    private data class CachedRule(val rule: Rule, val matchers: List<CompiledMatcher>)

    private lateinit var repository: RulesRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Rules collection failed", t)
    })
    private val handler = Handler(Looper.getMainLooper())
    private val writer by lazy { ScreenshotWriter.get(this) }
    private val logWriter by lazy { EventLogWriter.get(this) }
    private val actionExecutors: List<ActionExecutor> by lazy {
        listOf(ScreenshotActionExecutor { requestScreenshot() })
    }
    private val lastFired = mutableMapOf<String, Long>()
    private val scanExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, THREAD_NAME) }
    private val scanInProgress = AtomicBoolean(false)

    @Volatile
    var rules: List<Rule> = emptyList()
        private set

    @Volatile
    private var cachedRules: List<CachedRule> = emptyList()

    override fun onCreate() {
        super.onCreate()
        repository = RulesRepository(this)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "Service connected")
        scope.launch {
            try {
                repository.rulesFlow.collect { loaded ->
                    cachedRules = loaded.map { rule ->
                        CachedRule(rule, rule.matchers.map { matcher ->
                            CompiledMatcher(matcher, RuleValidator.compile(matcher))
                        })
                    }
                    rules = loaded
                    Log.i(TAG, "Rules loaded: ${loaded.size}")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to collect rules", t)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: return
        val applicable = cachedRules.filter { cached ->
            cached.rule.enabled && cached.rule.packageName == packageName
        }
        if (applicable.isEmpty()) return
        if (!scanInProgress.compareAndSet(false, true)) return

        scanExecutor.execute {
            try {
                processPackage(packageName)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to process accessibility event", t)
            } finally {
                scanInProgress.set(false)
            }
        }
    }

    private fun processPackage(packageName: String) {
        val applicable = cachedRules.filter { cached ->
            cached.rule.enabled && cached.rule.packageName == packageName
        }
        if (applicable.isEmpty()) return

        val roots = collectNodes()
        if (roots.isEmpty()) {
            Log.w(TAG, "No nodes collected for $packageName")
            return
        }
        val nodes = flattenNodes(roots)

        val now = SystemClock.elapsedRealtime()
        for (cached in applicable) {
            val matched = findMatches(cached, nodes)
            if (!isMatched(cached, matched)) {
                Log.d(TAG, "Rule '${cached.rule.name}' not matched on $packageName (${nodes.size} nodes)")
                continue
            }

            val last = lastFired[cached.rule.id]
            if (last != null && now - last < cached.rule.cooldownMs) {
                Log.d(TAG, "Rule '${cached.rule.name}' matched but cooldown")
                continue
            }
            lastFired[cached.rule.id] = now
            Log.i(TAG, "Rule '${cached.rule.name}' matched, logging ${nodes.size} nodes")

            logWriter.enqueue(
                ruleName = cached.rule.name,
                roots = roots
            )

            val actions = cached.rule.actions
            val delayMs = cached.rule.delayMs.coerceAtLeast(0L)
            val actionRunnable = Runnable {
                try {
                    actionExecutors.forEach { executor ->
                        actions.forEach { action -> executor.execute(action) }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to execute actions for '${cached.rule.name}'", t)
                }
            }
            if (delayMs == 0L) {
                handler.post(actionRunnable)
            } else {
                handler.postDelayed(actionRunnable, delayMs)
            }
        }
    }

    private fun collectNodes(): List<LogNode> {
        val roots = try {
            windows.orEmpty().mapNotNull { window ->
                try {
                    window.root
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to get window root", e)
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get windows", e)
            emptyList()
        }
        val effective = if (roots.isEmpty()) listOfNotNull(rootInActiveWindow) else roots
        val budget = IntArray(1) { MAX_NODES }
        return effective.mapNotNull { root ->
            try {
                readNode(root, 0, budget)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to scan window", e)
                null
            }
        }
    }

    private fun readNode(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): LogNode? {
        if (depth > MAX_DEPTH || budget[0] <= 0) return null
        budget[0]--

        val className: String
        val text: String
        val description: String
        val viewId: String
        try {
            className = node.className?.toString().orEmpty()
            text = node.text?.toString().orEmpty()
            description = node.contentDescription?.toString().orEmpty()
            viewId = node.viewIdResourceName.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read node", e)
            return null
        }

        val childCount = try {
            node.childCount
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get child count", e)
            0
        }

        val children = ArrayList<LogNode>(childCount)
        for (index in 0 until childCount) {
            if (budget[0] <= 0) break
            val child = try {
                node.getChild(index)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to get child at $index", e)
                null
            } ?: continue

            try {
                readNode(child, depth + 1, budget)?.let(children::add)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to scan child at $index", e)
            }
        }

        return LogNode(
            className = className,
            text = text,
            description = description,
            viewId = viewId,
            children = children
        )
    }

    private fun flattenNodes(roots: List<LogNode>): List<LogNode> {
        val result = ArrayList<LogNode>()
        fun visit(node: LogNode) {
            result.add(node)
            for (child in node.children) visit(child)
        }
        roots.forEach(::visit)
        return result
    }

    private fun findMatches(
        cached: CachedRule,
        nodes: List<LogNode>
    ): List<Pair<CompiledMatcher, LogNode>> =
        cached.matchers.mapNotNull { compiled ->
            nodes.firstOrNull { node -> matches(compiled, node) }?.let { compiled to it }
        }

    private fun isMatched(
        cached: CachedRule,
        matches: List<Pair<CompiledMatcher, LogNode>>
    ): Boolean {
        if (cached.matchers.isEmpty()) return false
        return if (cached.rule.matchMode == MatchMode.ALL) {
            matches.size == cached.matchers.size
        } else {
            matches.isNotEmpty()
        }
    }

    private fun matches(compiled: CompiledMatcher, node: LogNode): Boolean {
        val value = when (compiled.matcher.field) {
            MatcherField.TEXT -> node.text
            MatcherField.DESCRIPTION -> node.description
            MatcherField.VIEW_ID -> node.viewId
        }
        return when (compiled.matcher.op) {
            MatchOp.CONTAINS -> value.contains(compiled.matcher.value)
            MatchOp.EQUALS -> value == compiled.matcher.value
            MatchOp.REGEX -> compiled.regex?.containsMatchIn(value) ?: false
        }
    }

    private fun requestScreenshot() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, screenshotCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request screenshot", e)
        }
    }

    private val screenshotCallback = object : TakeScreenshotCallback {
        override fun onSuccess(result: ScreenshotResult) {
            var copy: Bitmap? = null
            try {
                val hardwareBitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                try {
                    copy = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    hardwareBitmap?.recycle()
                }
                if (copy == null) {
                    Log.w(TAG, "Failed to copy screenshot hardware buffer")
                } else {
                    writer.enqueue(copy)
                    copy = null
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to process screenshot", t)
            } finally {
                copy?.recycle()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    try {
                        result.hardwareBuffer.close()
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to close screenshot hardware buffer", e)
                    }
                }
            }
        }

        override fun onFailure(errorCode: Int) {
            if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                Log.w(TAG, "Screenshot rate limited by system")
            } else {
                Log.w(TAG, "Screenshot failed with error $errorCode")
            }
        }
    }

    override fun onInterrupt() {
        // No actions to interrupt.
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        scanExecutor.shutdownNow()
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "RuleService"
        const val THREAD_NAME = "rule-scan"
        const val MAX_DEPTH = 40
        const val MAX_NODES = 2000
    }
}
