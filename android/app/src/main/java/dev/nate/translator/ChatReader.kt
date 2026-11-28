package dev.nate.translator

import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/** [text] is the message text's rect; [bubble] is the whole bubble shape around it. */
data class Bubble(
    val text: String, val bounds: Rect, val bubble: Rect, val fromMe: Boolean, val node: AccessibilityNodeInfo,
    /** The message's whole container (message_bubble_context), shared by a bubble and its quote. */
    val container: Rect? = null,
)

data class ChatScreen(
    val title: String,
    val bubbles: List<Bubble>,
    /** Quoted replies shown inside a bubble; [Bubble.bubble] is just the quote text area. */
    val quotes: List<Bubble>,
    val compose: AccessibilityNodeInfo,
    val composeBounds: Rect,
    val composeText: String,
    val sendBounds: Rect?,
    val emojiBounds: Rect?,
    val listTop: Int,
    val listBottom: Int,
)

/**
 * Pulls the open conversation out of Google Messages' accessibility tree.
 *
 * Current Messages (Compose UI, late 2026) exposes test tags as view ids:
 * `top_app_bar`, `message_list`, `message_bubble_context` > … > `message_text`,
 * `compose_message_text`, `Compose:Draft:Send`. Those are used when present, with
 * layout heuristics as the fallback so an update degrades instead of breaking.
 */
object ChatReader {
    private val CYRILLIC = Regex("\\p{IsCyrillic}")

    fun hasCyrillic(s: CharSequence) = CYRILLIC.containsMatchIn(s)

    private fun AccessibilityNodeInfo.tag() = viewIdResourceName?.substringAfterLast('/')

    fun read(root: AccessibilityNodeInfo, screenW: Int, screenH: Int, density: Float): ChatScreen? {
        val texts = mutableListOf<Triple<AccessibilityNodeInfo, Rect, Rect?>>()   // node, rect, enclosing bubble
        var compose: AccessibilityNodeInfo? = null
        var composeBounds = Rect()
        var list: Rect? = null
        var appBar: Rect? = null
        var send: Rect? = null
        var emoji: Rect? = null
        var title: String? = null

        fun walk(node: AccessibilityNodeInfo, bubble: Rect?, inAppBar: Boolean) {
            val r = Rect().also(node::getBoundsInScreen)
            val tag = node.tag()
            var b = bubble
            var bar = inAppBar
            when (tag) {
                "message_bubble_context" -> b = r
                "top_app_bar" -> { appBar = r; bar = true }
                "message_list" -> list = r
                "Compose:Draft:Send" -> send = r
                "ComposeRowIcon:Emotive" -> emoji = r
            }
            if (node.isEditable) {
                if (compose == null || tag == "compose_message_text" || r.bottom > composeBounds.bottom) {
                    compose = node; composeBounds = r
                }
            } else if (!node.text.isNullOrBlank()) {
                if (bar && title == null) title = node.text.toString().trim()
                else if (!r.isEmpty) texts += Triple(node, r, b)
            }
            if (list == null && node.isScrollable && r.height() > screenH / 3) list = r
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, b, bar) }
        }
        walk(root, null, false)

        val composeNode = compose ?: return null
        // The list runs under the app bar and composer; only the gap between them is visible.
        val listTop = maxOf(list?.top ?: 0, appBar?.bottom ?: (screenH * 0.14).toInt())
        val listBottom = minOf(list?.bottom ?: composeBounds.top, composeBounds.top)

        val tagged = texts.any { (n, _, _) -> n.tag() == "message_text" }
        val candidates = texts.filter { (n, r, _) ->
            (!tagged || n.tag() == "message_text") &&
                r.bottom > listTop && r.top < listBottom && hasCyrillic(n.text)
        }
        // A bubble is the text plus Messages' fixed padding (17.5dp × 8.75dp). The
        // message_bubble_context can be much taller (quoted reply, link preview), so it only
        // decides the side, and the drawn shape is clamped inside it.
        val padX = (17.5f * density).toInt()
        val padY = (8.75f * density).toInt()
        // Their bubbles hug the left edge (x≈9dp); yours start ≥85dp in, even when short.
        val sideCut = (40 * density).toInt()
        val bubbles = candidates.map { (n, r, b) ->
            val shape = Rect(r.left - padX, r.top - padY, r.right + padX, r.bottom + padY)
            b?.let { shape.intersect(it) }
            val left = b?.left ?: shape.left
            Bubble(n.text.toString().trim(), r, shape, fromMe = left > sideCut, node = n, container = b)
        }

        // Quoted replies: other Cyrillic text inside a bubble. The line just above names the
        // original sender ("You" = you), which picks the same cache entry as the original.
        val quotes = if (!tagged) emptyList() else texts.filter { (n, r, b) ->
            b != null && n.tag() != "message_text" && hasCyrillic(n.text) &&
                r.bottom > listTop && r.top < listBottom
        }.map { (n, r, b) ->
            val header = texts.filter { (h, hr, hb) -> hb == b && h !== n && hr.bottom <= r.top + 4 }
                .maxByOrNull { it.second.bottom }?.first?.text?.toString()?.trim()
            val fromMe = header?.equals("You", ignoreCase = true) ?: false
            val pad = (2 * density).toInt()
            Bubble(n.text.toString().trim(), r, Rect(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad), fromMe, n, b)
        }

        val composeText = if (composeNode.isShowingHintText) "" else composeNode.text?.toString() ?: ""
        return ChatScreen(title ?: "", bubbles, quotes, composeNode, composeBounds, composeText, send, emoji, listTop, listBottom)
    }

    fun dump(root: AccessibilityNodeInfo, tag: String) {
        fun rec(n: AccessibilityNodeInfo, depth: Int) {
            val r = Rect().also(n::getBoundsInScreen)
            val flags = buildString {
                if (n.isEditable) append(" EDIT")
                if (n.isScrollable) append(" SCROLL")
                if (n.isClickable) append(" CLICK")
            }
            Log.d(tag, "${"  ".repeat(depth)}${n.className?.toString()?.substringAfterLast('.')} " +
                "id=${n.tag()} text=${n.text?.toString()?.take(60)?.let { "\"$it\"" }} " +
                "desc=${n.contentDescription?.toString()?.take(60)?.let { "\"$it\"" }} $r$flags")
            for (i in 0 until n.childCount) n.getChild(i)?.let { rec(it, depth + 1) }
        }
        rec(root, 0)
    }
}
