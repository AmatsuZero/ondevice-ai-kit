package io.ondeviceai.demo

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/** Walkie-talkie flow through the Compose accessibility surface; never grants microphone. */
class WalkieInstrumentation : Instrumentation() {
    private val facts = Bundle()
    private var checkName = "launch"
    private var index = 0

    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        try {
            uiAutomation.serviceInfo?.let { info ->
                info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
                uiAutomation.serviceInfo = info
            }
            startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            var inputText = ""
            var convertedText = ""

            step("capability") { click(node(CAPABILITY, scroll = true)) }
            step("fileDspResult") {
                click(node(listOf("voice-effect-high"), scroll = true))
                click(node(listOf("voice-process"), scroll = true, enabledOnly = true))
                val output = node(listOf("voice-output"), scroll = true, enabledOnly = false, timeout = 60_000)
                convertedText = output.text?.toString().orEmpty()
                check(convertedText.isNotBlank())
                inputText = node(listOf("voice-input"), scroll = true, enabledOnly = false).text?.toString().orEmpty()
                check(inputText.isNotBlank())
                facts.putString("fileInput", inputText)
                facts.putString("fileOutput", convertedText)
            }
            step("enterWalkie") {
                click(node(listOf("voice-mode-walkie"), scroll = true))
                val currentRoot = root()
                check(currentRoot != null && currentRoot.packageName?.toString() == targetContext.packageName)
                check(find(currentRoot) { n ->
                    n.viewIdResourceName == "voice-stop-record" ||
                        n.viewIdResourceName?.endsWith(":id/voice-stop-record") == true
                } == null)
                val press = node(listOf("walkie-press"), scroll = true, enabledOnly = false)
                check(!press.isEnabled)
                facts.putString("walkieEntry", "no-mic-prompt")
            }
            step("switchModesAndVoices") {
                click(node(listOf("walkie-mode-ai"), scroll = true))
                click(node(listOf("walkie-voice-VOICE_C"), scroll = true))
                val aiSelection = node(listOf("walkie-selection"), scroll = true, enabledOnly = false).text?.toString().orEmpty()
                check(aiSelection.isNotBlank())

                click(node(listOf("walkie-mode-dsp"), scroll = true))
                click(node(listOf("walkie-voice-UNCLE"), scroll = true))
                val dspSelection = node(listOf("walkie-selection"), scroll = true, enabledOnly = false).text?.toString().orEmpty()
                check(dspSelection.isNotBlank() && dspSelection != aiSelection)

                click(node(listOf("walkie-mode-ai"), scroll = true))
                val rememberedAi = node(listOf("walkie-selection"), scroll = true, enabledOnly = false).text?.toString().orEmpty()
                check(rememberedAi == aiSelection)

                click(node(listOf("walkie-mode-dsp"), scroll = true))
                val rememberedDsp = node(listOf("walkie-selection"), scroll = true, enabledOnly = false).text?.toString().orEmpty()
                check(rememberedDsp == dspSelection)

                facts.putString("aiSelection", aiSelection)
                facts.putString("dspSelection", dspSelection)
            }
            step("returnFileMode") {
                click(node(listOf("voice-mode-file"), scroll = true))
                val inputAfter = node(listOf("voice-input"), scroll = true, enabledOnly = false).text?.toString().orEmpty()
                check(inputAfter == inputText)
                val outputAfter = node(listOf("voice-output"), scroll = true, enabledOnly = false, timeout = 15_000).text?.toString().orEmpty()
                check(outputAfter == convertedText)
                check(root()?.let { find(it) { n ->
                    n.viewIdResourceName == "voice-stop-record" ||
                        n.viewIdResourceName?.endsWith(":id/voice-stop-record") == true
                } } == null)
                facts.putString("filePreserved", "true")
            }
            facts.putString("status", "passed")
        } catch (error: Throwable) {
            facts.putString("status", "failed")
            facts.putString("failure", checkName)
            facts.putString("errorClass", error.javaClass.name)
            facts.putString("errorMessage", error.message)
            report("fail", checkName)
        } finally {
            screenshot()
            finish(-1, facts)
        }
    }

    private companion object {
        val CAPABILITY = listOf("capability-voice_effects", "变声", "语音变声", "语音特效", "语音效果")
    }

    private fun step(name: String, block: () -> Unit) {
        checkName = name; index++
        report("start", name)
        block()
        facts.putString(name, "passed")
        report("pass", name)
    }

    private fun report(kind: String, name: String) {
        sendStatus(when (kind) { "start" -> 1; "pass" -> 0; "fail" -> -2; else -> 1 }, Bundle().apply {
            putString("class", this@WalkieInstrumentation.javaClass.name)
            putString("test", name)
            putInt("numtests", 5)
            putInt("current", index)
            putString("status", kind)
            putString("check", name)
        })
    }

    private val AccessibilityNodeInfo.bounds: android.graphics.Rect
        get() = android.graphics.Rect().also { getBoundsInScreen(it) }

    private fun root(): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT >= 34) uiAutomation.clearCache()
        return uiAutomation.rootInActiveWindow
    }

    private fun find(node: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) node.getChild(i)?.let { find(it, predicate)?.let { found -> return found } }
        return null
    }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        var guard = 0
        while (cur != null && guard++ < 12) {
            if (cur.isClickable && cur.packageName?.toString() == targetContext.packageName) return cur
            cur = cur.parent
        }
        return null
    }

    private fun click(n: AccessibilityNodeInfo) {
        val target = if (n.isClickable) n else clickable(n)
        check(target != null && target.isVisibleToUser && target.isEnabled &&
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun node(matches: List<String>, scroll: Boolean = false, timeout: Long = 15_000,
                     byText: Boolean = false, enabledOnly: Boolean = true): AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + timeout
        var forward = true
        var forwardScrolls = 0
        var scrolls = 0
        while (SystemClock.uptimeMillis() < end) {
            val currentRoot = root()
            if (currentRoot != null && currentRoot.packageName?.toString() == targetContext.packageName) {
                find(currentRoot) { n ->
                    n.isVisibleToUser && (!enabledOnly || n.isEnabled) &&
                        matches.any { m -> if (byText) n.text?.toString() == m
                            else n.viewIdResourceName == m || n.viewIdResourceName?.endsWith(":id/$m") == true ||
                                n.contentDescription?.toString() == m || n.text?.toString() == m }
                }?.let { return it }
                if (scroll && scrolls < 20) {
                    if (forward && forwardScrolls >= 6) forward = false
                    val scrollers = mutableListOf<AccessibilityNodeInfo>()
                    find(currentRoot) { n ->
                        if (n.isScrollable && n.isVisibleToUser && n.isEnabled &&
                            n.packageName?.toString() == targetContext.packageName) scrollers += n
                        false
                    }
                    val scroller = scrollers.minByOrNull { it.bounds.let { b -> b.width() * b.height() } }
                    if (scroller != null) {
                        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        if (scroller.performAction(action)) {
                            scrolls++
                            if (forward) forwardScrolls++
                            SystemClock.sleep(600)
                        } else forward = !forward
                    } else forward = !forward
                }
            }
            SystemClock.sleep(200)
        }
        dumpFailureTree(matches)
        error("missing node: ${matches.joinToString("|")}")
    }

    private fun dumpFailureTree(matches: List<String>) {
        try {
            val currentRoot = root() ?: return
            val sb = StringBuilder()
            fun walk(n: AccessibilityNodeInfo, depth: Int) {
                if (n.packageName?.toString() == targetContext.packageName) {
                    val b = n.bounds
                    sb.append("  ".repeat(depth))
                        .append("id=").append(n.viewIdResourceName)
                        .append(" desc=").append(n.contentDescription)
                        .append(" text=").append(n.text)
                        .append(" enabled=").append(n.isEnabled)
                        .append(" visible=").append(n.isVisibleToUser)
                        .append(" bounds=").append(b)
                        .append('\n')
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
            }
            walk(currentRoot, 0)
            File(targetContext.cacheDir, "walkie-failure.txt").writeText(sb.toString())
        } catch (_: Throwable) { }
    }

    private fun screenshot(name: String = "walkie-acceptance") {
        try {
            val bitmap: Bitmap = uiAutomation.takeScreenshot() ?: return
            File(targetContext.cacheDir, "$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } catch (_: Throwable) { }
    }
}
