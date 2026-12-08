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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DumpService : AccessibilityService() {

    private data class CompiledMatcher(val matcher: Matcher, val regex: Regex?)
    private data class CachedRule(val rule: Rule, val matchers: List<CompiledMatcher>)

    private lateinit var repository: RulesRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val handler = Handler(Looper.getMainLooper())
    private val writer by lazy { ScreenshotWriter.get(this) }
    private val logWriter by lazy { EventLogWriter.get(this) }
    private val actionExecutors: List<ActionExecutor> by lazy {
        listOf(ScreenshotActionExecutor { requestScreenshot() })
    }
    private val lastFired = mutableMapOf<String, Long>()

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
            repository.rulesFlow.collect { loaded ->
                cachedRules = loaded.map { rule ->
                    CachedRule(rule, rule.matchers.map { matcher ->
                        CompiledMatcher(matcher, RuleValidator.compile(matcher))
                    })
                }
                rules = loaded
                Log.i(TAG, "Rules loaded: ${loaded.size}")
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        try {
            val packageName = event.packageName?.toString() ?: return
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
                handler.postDelayed({
                    actionExecutors.forEach { executor ->
                        actions.forEach { action -> executor.execute(action) }
                    }
                }, cached.rule.delayMs.coerceAtLeast(0L))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle accessibility event", e)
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
        return effective.mapNotNull { root ->
            try {
                readNode(root, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to scan window", e)
                null
            }
        }
    }

    private fun readNode(node: AccessibilityNodeInfo, depth: Int): LogNode? {
        if (depth > MAX_DEPTH) return null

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
            val child = try {
                node.getChild(index)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to get child at $index", e)
                null
            } ?: continue

            try {
                readNode(child, depth + 1)?.let(children::add)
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
                copy = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                hardwareBitmap?.recycle()
                if (copy == null) Log.w(TAG, "Failed to copy screenshot hardware buffer")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to copy screenshot hardware buffer", e)
            } finally {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    try {
                        result.hardwareBuffer.close()
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to close screenshot hardware buffer", e)
                    }
                }
            }
            if (copy != null) writer.enqueue(copy)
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
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "RuleService"
        const val MAX_DEPTH = 40
    }
}
