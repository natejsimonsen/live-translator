package dev.nate.translator

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Executors

class TranslatorService : AccessibilityService() {
    companion object {
        const val TAG = "Translator"
        const val MESSAGES = "com.google.android.apps.messaging"
        private val LATIN = Regex("[A-Za-z]")
        private const val RETRY_MS = 15_000L
    }

    private lateinit var prefs: Prefs
    private lateinit var api: Api
    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val incoming = Executors.newSingleThreadExecutor()   // keeps history order on the Mac
    private val outgoing = Executors.newSingleThreadExecutor()   // replies don't wait behind a backlog

    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 1000
    }
    private val pending = HashSet<String>()
    private val failed = HashMap<String, Long>()
    private val drafts = HashMap<String, String>()   // Ukrainian we inserted -> the English you typed

    private var layer: FrameLayout? = null
    private var clip: FrameLayout? = null
    private var content: FrameLayout? = null            // moves as one during scroll tracking
    private val views = HashMap<String, TextView>()
    private var chip: TextView? = null
    private var chipParams: WindowManager.LayoutParams? = null
    private var screen: ChatScreen? = null
    private var chat = ""
    private var undo: Pair<String, String>? = null   // (ukrainian, english)
    private var translatingReply = false
    private var lastDump = 0L

    private val refreshRunnable = Runnable { refreshQueued = false; refresh() }

    override fun onServiceConnected() {
        prefs = Prefs(this)
        api = Api(prefs)
        wm = getSystemService(WindowManager::class.java)
        Log.i(TAG, "service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName == packageName) return   // our own overlays
        schedule(if (tracking) 150 else 80)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        layer?.let { wm.removeView(it) }
        chip?.let { wm.removeView(it) }
        badges.values.forEach { wm.removeView(it.view) }
        incoming.shutdownNow(); outgoing.shutdownNow()
        trackerThread.quitSafely()
        super.onDestroy()
    }

    private var refreshQueued = false

    /** Debounced normally; while scrolling, throttled instead so new bubbles still fill in. */
    private fun schedule(delay: Long) {
        if (tracking && refreshQueued && delay > 0) return
        main.removeCallbacks(refreshRunnable)
        refreshQueued = true
        main.postDelayed(refreshRunnable, delay)
    }

    private fun messagesRoot(): AccessibilityNodeInfo? =
        windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.root?.takeIf { it.packageName == MESSAGES }

    private fun refresh() {
        val root = messagesRoot() ?: return hideAll("not in Messages")
        val size = wm.currentWindowMetrics.bounds
        if (prefs.debug && System.currentTimeMillis() - lastDump > 3000) {
            lastDump = System.currentTimeMillis()
            ChatReader.dump(root, "$TAG-tree")
        }
        val s = ChatReader.read(root, size.width(), size.height(), resources.displayMetrics.density) ?: return hideAll("no compose field")
        if (prefs.debug) Log.d(TAG, "chat='${s.title}' list=${s.listTop}..${s.listBottom} bubbles=${s.bubbles.map { (if (it.fromMe) "me" else "them") + it.bubble }}")
        val contact = prefs.contact
        if (contact.isNotBlank() && !s.title.contains(contact, ignoreCase = true)) return hideAll("title='${s.title}'")
        status("draw bubbles=${s.bubbles.size} quotes=${s.quotes.size} original=${showingOriginal.size}")

        if (s.title != chat) lastThemeCheck = 0
        screen = s
        chat = s.title.ifBlank { "Them" }
        checkTheme(s)
        s.bubbles.forEach(::request)
        s.quotes.forEach(::request)
        // Mid-scroll, keep the tracker's reference point: place everything relative to where
        // this snapshot saw the anchor bubble, so a refresh never yanks the overlays.
        val seenAnchor = if (tracking) s.bubbles.firstOrNull { key(it) == anchorKey } else null
        if (seenAnchor != null) {
            drawBubbles(s, shift = anchorTop - seenAnchor.bounds.top, keepTranslation = true)
        } else if (tracking) {
            // Snapshot lost the anchor mid-scroll (fast fling): repositioning now would jump.
            // The tracker keeps things moving and settles with a full refresh.
        } else {
            drawBubbles(s, shift = 0, keepTranslation = false)
            setAnchor(s)
        }
        keepTracking(s)
        drawChip(s)
    }

    /** Messages whose original Ukrainian is showing (their badge was tapped). */
    private val showingOriginal = HashSet<String>()

    private fun toggleOriginal(b: Bubble) {
        val s = screen ?: return
        val keys = listOf(key(b)) + s.quotes.filter { it.container != null && it.container == b.container }.map { "q|" + key(it) }
        if (key(b) in showingOriginal) showingOriginal.removeAll(keys.toSet()) else showingOriginal.addAll(keys)
        schedule(0)
    }

    private fun key(b: Bubble) = "${if (b.fromMe) "m" else "t"}|$chat|${b.text}"

    private fun request(b: Bubble) {
        val k = key(b)
        if (k in cache || k in pending) return
        failed[k]?.let { if (System.currentTimeMillis() - it < RETRY_MS) return }
        // A reply you sent with → UK: show the English you typed, and only tell the Mac
        // about it (as conversation context) instead of translating it back.
        val known = if (b.fromMe) drafts[b.text] else null
        if (known != null) cache[k] = known else pending += k
        val chatName = chat
        incoming.execute {
            try {
                val en = api.translate(chatName, b.text, b.fromMe, "to_en", known)
                if (known != null) return@execute
                main.post { if (k !in cache) cache[k] = en; pending -= k; failed -= k; schedule(0) }
            } catch (e: Exception) {
                Log.w(TAG, "translate failed: $e")
                main.post { pending -= k; failed[k] = System.currentTimeMillis(); schedule(0) }
            }
        }
    }

    // ---- English laid over each bubble ------------------------------------------------------

    private fun drawBubbles(s: ChatScreen, shift: Int, keepTranslation: Boolean) {
        ensureLayer()
        val clip = clip!!
        // Clip to the visible gap between app bar and composer, like the real list.
        (clip.layoutParams as FrameLayout.LayoutParams).let {
            if (it.topMargin != s.listTop || it.height != s.listBottom - s.listTop) {
                it.topMargin = s.listTop; it.height = s.listBottom - s.listTop
                clip.layoutParams = it
            }
        }
        layer!!.visibility = View.VISIBLE
        val content = content!!
        if (!keepTranslation) content.translationY = 0f   // fresh positions; tracking restarts from here

        // Reuse views by message so a refresh only nudges them, never flickers them.
        val seen = HashSet<String>()
        for (b in s.bubbles) {
            val k = key(b)
            val en = cache[k]
            val (id, view) = when {
                k in showingOriginal -> continue
                en != null -> k to (views[k] ?: englishBubble()).also { styleBubble(it, b, en) }
                k in failed -> "!$k" to (views["!$k"] ?: badge()).also { placeBadge(it, b, "⚠ Mac unreachable") }
                k in pending -> "…$k" to (views["…$k"] ?: badge()).also { placeBadge(it, b, "…") }
                else -> continue
            }
            view.y += shift - s.listTop
            if (view.parent == null) content.addView(view)
            views[id] = view
            seen += id
        }
        for (q in s.quotes) {
            if ("q|" + key(q) in showingOriginal) continue
            val en = cache[key(q)] ?: continue
            val id = "q|" + key(q) + "|" + q.bounds.top   // the same message can be quoted twice
            val view = (views[id] ?: englishBubble()).also { styleQuote(it, q, en) }
            view.y += shift - s.listTop
            if (view.parent == null) content.addView(view)
            views[id] = view
            seen += id
        }
        views.keys.filter { it !in seen }.forEach { content.removeView(views.remove(it)) }
        drawBadges(s, shift)
    }

    // ---- Original/English badges ------------------------------------------------------------
    //
    // Messages doesn't report taps on its (Compose) bubbles, and our overlay must stay
    // untouchable so scrolling and reactions keep working. So each translated bubble gets a
    // tiny badge of its own — a separate touchable window in the empty margin beside it
    // (right of Lena's bubbles, left of yours). Everything else still goes to Messages.

    private class Badge(val view: TextView, val lp: WindowManager.LayoutParams, var baseY: Int, var bubble: Bubble)
    private val badges = HashMap<String, Badge>()

    private fun drawBadges(s: ChatScreen, shift: Int) {
        val size = dp(28)
        val screenW = wm.currentWindowMetrics.bounds.width()
        val seen = HashSet<String>()
        for (b in s.bubbles) {
            val k = key(b)
            if (cache[k] == null) continue
            val badge = badges[k] ?: newBadge().also { badges[k] = it }
            badge.bubble = b
            badge.view.text = if (k in showingOriginal) "EN" else "UA"
            badge.lp.x = if (b.fromMe) (b.bubble.left - size - dp(6)).coerceAtLeast(dp(2))
                else (b.bubble.right + dp(6)).coerceAtMost(screenW - size - dp(2))
            badge.baseY = b.bubble.centerY() - size / 2 + shift
            seen += k
        }
        badges.keys.filter { it !in seen }.forEach { k -> badges.remove(k)?.let { wm.removeView(it.view) } }
        moveBadges(content?.translationY?.toInt() ?: 0)
    }

    /** Badges are separate windows, so scroll tracking moves them too. */
    private fun moveBadges(dy: Int) {
        val s = screen ?: return
        val size = dp(28)
        for (b in badges.values) {
            val y = b.baseY + dy
            val visible = y >= s.listTop && y + size <= s.listBottom && layer?.visibility == View.VISIBLE
            b.view.visibility = if (visible) View.VISIBLE else View.GONE
            if (b.lp.y != y) { b.lp.y = y; wm.updateViewLayout(b.view, b.lp) }
        }
    }

    private fun newBadge(): Badge {
        val lp = overlayParams(dp(28), dp(28), WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        val v = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(210, 0x0d, 0x76, 0x80))
            }
        }
        val badge = Badge(v, lp, 0, Bubble("", Rect(), Rect(), false, AccessibilityNodeInfo()))
        v.setOnClickListener { toggleOriginal(badge.bubble) }
        wm.addView(v, lp)
        return badge
    }

    private fun englishBubble() = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        gravity = Gravity.CENTER_VERTICAL
        ellipsize = TextUtils.TruncateAt.END
        layoutParams = FrameLayout.LayoutParams(0, 0)
        background = GradientDrawable()
    }

    private fun styleBubble(v: TextView, b: Bubble, english: String) {
        val r = b.bubble
        val (bg, fg) = colors(b.fromMe)
        if (v.text.toString() != english) v.text = english
        v.setTextColor(fg)
        (v.background as GradientDrawable).apply {
            cornerRadius = minOf(dp(22), r.height() / 2).toFloat()
            setColor(bg)
        }
        // Same insets as the real text inside the real bubble.
        v.setPadding(b.bounds.left - r.left, b.bounds.top - r.top, r.right - b.bounds.right, r.bottom - b.bounds.bottom)
        val lp = v.layoutParams as FrameLayout.LayoutParams
        if (lp.width != r.width() || lp.height != r.height()) {
            lp.width = r.width(); lp.height = r.height()
            v.layoutParams = lp
            v.setAutoSizeTextTypeUniformWithConfiguration(10, 16, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        v.x = r.left.toFloat()
        v.y = r.top.toFloat()
    }

    private fun styleQuote(v: TextView, q: Bubble, english: String) {
        val r = q.bubble
        val bg = palette().quote
        if (v.text.toString() != english) v.text = english
        v.setTextColor(palette().quoteText)
        (v.background as GradientDrawable).apply { cornerRadius = 0f; setColor(bg) }
        val pad = q.bounds.left - r.left
        v.setPadding(pad, pad, pad, pad)
        v.gravity = Gravity.TOP
        val lp = v.layoutParams as FrameLayout.LayoutParams
        if (lp.width != r.width() || lp.height != r.height()) {
            lp.width = r.width(); lp.height = r.height()
            v.layoutParams = lp
            v.setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        v.x = r.left.toFloat()
        v.y = r.top.toFloat()
    }

    private fun badge() = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(Color.WHITE)
        setPadding(dp(6), dp(1), dp(6), dp(2))
        background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(Color.argb(200, 0x0d, 0x76, 0x80)) }
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun placeBadge(v: TextView, b: Bubble, text: String) {
        v.text = text
        v.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        v.x = (if (b.fromMe) b.bubble.left else b.bubble.right - v.measuredWidth).toFloat()
        v.y = (b.bubble.bottom - v.measuredHeight / 2).toFloat()
    }

    // ---- Scroll tracking --------------------------------------------------------------------
    //
    // Messages reports scrolls only ~10×/s and ~100ms late, which made the overlays jump.
    // Instead, while the chat is on screen a background thread re-reads ONE bubble's position
    // (bypassing the accessibility cache) — every 33ms at rest, every frame while it moves —
    // and shifts all overlays by the same amount, so they glide with the list. When that
    // bubble nears an edge it hands off to one near the middle without moving anything.
    // Full refreshes (new bubbles, text) still happen on events and when scrolling settles.
    //
    // Coordinates: overlays sit at base = snapshotY + (anchorTop − snapshotAnchorY); the
    // content layer is translated by dy = anchorFreshY − anchorTop.

    private val trackerThread = android.os.HandlerThread("scroll-tracker").apply { start() }
    private val tracker = Handler(trackerThread.looper)
    @Volatile private var anchor: AccessibilityNodeInfo? = null
    @Volatile private var anchorTop = 0
    @Volatile private var anchorKey: String? = null
    @Volatile private var tracking = false          // the list is moving right now
    @Volatile private var chatVisible = false
    @Volatile private var visTop = 0
    @Volatile private var visBottom = 0
    @Volatile private var lastDy = 0
    private var looping = false
    private var lastMove = 0L
    private var lastY = Int.MIN_VALUE

    private fun setAnchor(s: ChatScreen) {
        val mid = (s.listTop + s.listBottom) / 2
        val b = s.bubbles.minByOrNull { Math.abs(it.bounds.centerY() - mid) }
        anchor = b?.let { AccessibilityNodeInfo(it.node) }
        anchorKey = b?.let(::key)
        anchorTop = b?.bounds?.top ?: 0
        lastY = anchorTop
        lastDy = 0
    }

    /** Called from refresh() whenever the chat is showing. */
    private fun keepTracking(s: ChatScreen) {
        visTop = s.listTop; visBottom = s.listBottom
        chatVisible = true
        if (!looping) { looping = true; tracker.post(trackStep) }
    }

    /** On the tracker thread: pick a bubble near the middle, keeping dy continuous. */
    private fun handOff(): Boolean {
        val root = messagesRoot() ?: return false
        val size = wm.currentWindowMetrics.bounds
        val s = ChatReader.read(root, size.width(), size.height(), resources.displayMetrics.density) ?: return false
        val mid = (s.listTop + s.listBottom) / 2
        for (b in s.bubbles.sortedBy { Math.abs(it.bounds.centerY() - mid) }) {
            val n = AccessibilityNodeInfo(b.node)
            val r = Rect()
            if (!n.refresh()) continue
            n.getBoundsInScreen(r)
            if (r.isEmpty) continue
            anchorTop = r.top - lastDy
            anchorKey = "${if (b.fromMe) "m" else "t"}|$chat|${b.text}"
            lastY = r.top
            anchor = n
            if (prefs.debug) Log.d(TAG, "track handoff dy=$lastDy")
            return true
        }
        return false
    }

    private val trackStep = object : Runnable {
        override fun run() {
            if (!chatVisible) { looping = false; tracking = false; return }
            val now = System.currentTimeMillis()
            val r = Rect()
            val a = anchor
            val ok = a != null && a.refresh() && run { a.getBoundsInScreen(r); !r.isEmpty }
            val nearEdge = ok && (r.bottom < visTop + (visBottom - visTop) / 8 || r.top > visBottom - (visBottom - visTop) / 8)
            if (!ok || nearEdge) {
                if (!handOff()) {
                    tracker.postDelayed(this, 33)
                    return
                }
                anchor!!.getBoundsInScreen(r)
            }
            if (r.top != lastY) {
                if (!tracking && prefs.debug) Log.d(TAG, "track start step=${r.top - lastY}")
                lastY = r.top
                lastMove = now
                tracking = true
                val dy = r.top - anchorTop
                lastDy = dy
                main.post { content?.translationY = dy.toFloat(); moveBadges(dy) }
            } else if (tracking && now - lastMove > 300) {
                tracking = false
                if (prefs.debug) Log.d(TAG, "track settle")
                main.post { schedule(0) }   // settled: exact positions + any newly visible bubbles
            }
            tracker.postDelayed(this, if (tracking) 8 else 33)
        }
    }

    /**
     * Google Messages' bubble colours (measured on the Pixel). Messages has its own light/dark
     * setting independent of the system, so the theme is read from one pixel of its app bar —
     * outside our overlay, so nothing has to be hidden and nothing flickers.
     */
    private class Palette(val theirs: Int, val theirsText: Int, val mine: Int, val mineText: Int, val quote: Int, val quoteText: Int)

    private val light = Palette(
        Color.rgb(0xee, 0xee, 0xee), Color.rgb(0x1b, 0x1b, 0x1b),
        Color.rgb(0x61, 0x52, 0xa6), Color.WHITE,
        Color.rgb(0xf9, 0xf9, 0xf9), Color.rgb(0x44, 0x44, 0x44),
    )
    // Not measured yet — Messages here runs light. Material-style guesses until seen.
    private val darkPalette = Palette(
        Color.rgb(0x2b, 0x2b, 0x2b), Color.rgb(0xe3, 0xe3, 0xe3),
        Color.rgb(0x4f, 0x43, 0x8f), Color.WHITE,
        Color.rgb(0x1e, 0x1e, 0x1e), Color.rgb(0xc8, 0xc8, 0xc8),
    )
    @Volatile private var messagesDark = false
    private var lastThemeCheck = 0L

    private fun palette() = if (messagesDark) darkPalette else light

    private fun colors(fromMe: Boolean): Pair<Int, Int> =
        palette().let { if (fromMe) it.mine to it.mineText else it.theirs to it.theirsText }

    private fun checkTheme(s: ChatScreen) {
        val now = System.currentTimeMillis()
        if (tracking || now - lastThemeCheck < 60_000) return
        lastThemeCheck = now
        takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(shot: ScreenshotResult) {
                val hw = android.graphics.Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)
                val bmp = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                shot.hardwareBuffer.close()
                if (bmp == null) return
                // Just inside the bottom of the app bar, right of the title.
                val px = bmp.getPixel((bmp.width * 0.6).toInt(), (s.listTop - 12).coerceIn(0, bmp.height - 1))
                bmp.recycle()
                val lum = 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
                val dark = lum < 100
                if (dark != messagesDark) { messagesDark = dark; schedule(0) }
            }
            override fun onFailure(errorCode: Int) { Log.w(TAG, "screenshot failed: $errorCode") }
        })
    }

    private fun ensureLayer() {
        if (layer != null) return
        val lp = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        val l = FrameLayout(this)
        val c = FrameLayout(this).apply { clipChildren = true }
        val inner = FrameLayout(this).apply { clipChildren = false }
        c.addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        l.addView(c, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
        wm.addView(l, lp)
        layer = l; clip = c; content = inner
    }

    // ---- Reply chip: English in the compose box -> Ukrainian ------------------------------

    private fun drawChip(s: ChatScreen) {
        val typed = s.composeText.trim()
        undo?.let { if (typed != it.first) undo = null }
        val label = when {
            translatingReply -> "…"
            undo != null -> "↶"
            typed.isNotEmpty() && LATIN.containsMatchIn(typed) && !ChatReader.hasCyrillic(typed) -> "UK"
            else -> return hideChip()
        }
        val c = ensureChip()
        c.text = label
        c.visibility = View.VISIBLE
        c.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = c.measuredWidth
        val h = c.measuredHeight
        // Preferred: a round chip right over the emoji button (not needed mid-translation), then
        // the compose row right of the text field, clear of Send; last resort above the field.
        val e = s.emojiBounds
        val rowX = s.composeBounds.right + dp(6)
        val limit = (s.sendBounds?.left ?: wm.currentWindowMetrics.bounds.width()) - dp(6)
        val (x, y) = if (e != null) {
            (e.centerX() - w / 2) to (e.centerY() - h / 2)
        } else if (rowX + w <= limit) {
            rowX to s.composeBounds.centerY() - h / 2
        } else {
            (s.composeBounds.right - w) to (s.composeBounds.top - h - dp(8))
        }
        val lp = chipParams!!
        if (lp.x != x || lp.y != y) {
            lp.x = x; lp.y = y
            wm.updateViewLayout(c, lp)
        }
    }

    private fun onChipTap() {
        val s = screen ?: return
        if (translatingReply) return
        val u = undo
        if (u != null) {
            setComposeText(u.second)
            undo = null
            schedule(0)
            return
        }
        val english = s.composeText.trim()
        if (english.isEmpty()) return
        translatingReply = true
        drawChip(s)
        val chatName = chat
        outgoing.execute {
            val uk = try {
                api.translate(chatName, english, true, "to_uk")
            } catch (e: Exception) {
                Log.w(TAG, "reply failed: $e"); null
            }
            main.post {
                translatingReply = false
                if (uk == null) {
                    chip?.text = "⚠"
                    main.postDelayed({ schedule(0) }, 2000)
                } else {
                    drafts[uk.trim()] = english
                    undo = uk.trim() to english
                    setComposeText(uk)
                    schedule(150)
                }
            }
        }
    }

    private fun setComposeText(text: String) {
        val node = messagesRoot()?.let { root ->
            val size = wm.currentWindowMetrics.bounds
            ChatReader.read(root, size.width(), size.height(), resources.displayMetrics.density)?.compose
        } ?: return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun ensureChip(): TextView {
        chip?.let { return it }
        val lp = overlayParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0,
        )
        val c = TextView(this).apply {
            // A 44dp circle: sits on the emoji button without covering anything else.
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            width = dp(44); height = dp(44)
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.rgb(0x0d, 0x76, 0x80))
            }
            elevation = dp(3).toFloat()
            setOnClickListener { onChipTap() }
        }
        wm.addView(c, lp)
        chip = c; chipParams = lp
        return c
    }

    private fun overlayParams(w: Int, h: Int, extraFlags: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or extraFlags,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
    }

    private fun hideChip() { chip?.visibility = View.GONE }

    /** One line per second at most, no message text: why the overlay is (not) showing. */
    private var lastStatus = 0L
    private fun status(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastStatus > 1000) { lastStatus = now; Log.i(TAG, msg) }
    }

    private fun hideAll(why: String = "") {
        if (why.isNotEmpty()) status("hidden: $why")
        badges.values.forEach { it.view.visibility = View.GONE }
        chatVisible = false
        layer?.visibility = View.GONE
        hideChip()
    }


    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
