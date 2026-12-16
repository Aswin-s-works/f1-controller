package com.aswin.f1controller

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

private enum class Kind { BUTTON, THROTTLE, BRAKE, STICK_L, STICK_R, DPAD, WHEEL, TRIG_L, TRIG_R, PAGE, CENTRE, SETTINGS }

private class Ctl(val kind: Kind, val label: String, val sub: String, val bit: Int, val color: Int,
                  l: Float, t: Float, r: Float, b: Float) {
    val frac = RectF(l, t, r, b)
    val box = RectF()
}

private class Touch(val ctl: Ctl, val x0: Float, val y0: Float) { var x = x0; var y = y0 }

/** The whole screen: controls, multi-touch and the dashboard. */
@SuppressLint("ViewConstructor")
class ControllerView(ctx: Context, private val pad: Pad, private val dash: Dash, private val set: Settings,
                     private val links: Links, private val onCentre: () -> Unit, private val onSettings: () -> Unit) : View(ctx) {

    /** True on the driving page, false on the full gamepad page. */
    @Volatile var race = true; private set
    private var ctls: List<Ctl> = emptyList()
    private val touches = HashMap<Int, Touch>()
    private var touchBits = 0
    private var keyBits = 0
    private var latchBits = 0
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bold = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    private val normal = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val path = Path()
    private val tmp = RectF()
    private var ip = ""
    private var frame = 0

    init {
        isHapticFeedbackEnabled = true
        setBackgroundColor(BG)
        rebuild()
    }

    val tiltSteers get() = race && !set.touchSteer

    fun rebuild() {
        releaseAll()
        ctls = if (race) racePage() else padPage()
        place()
    }

    private fun b(label: String, sub: String, bit: Int, color: Int, l: Float, t: Float, r: Float, b: Float) =
        Ctl(Kind.BUTTON, label, sub, bit, color, l, t, r, b)

    private fun racePage(): List<Ctl> {
        val up = { l: Float, t: Float, r: Float, bt: Float -> b("+", "GEAR UP", Btn.A, GREEN, l, t, r, bt) }
        val down = { l: Float, t: Float, r: Float, bt: Float -> b("−", "GEAR DOWN", Btn.X, RED, l, t, r, bt) }
        val c = mutableListOf(
            Ctl(Kind.PAGE, "PAD", "for menus", 0, DIM, .17f, .03f, .28f, .17f),
            Ctl(Kind.CENTRE, "CENTRE", "wheel", 0, DIM, .17f, .19f, .28f, .33f),
            Ctl(Kind.SETTINGS, "SETTINGS", "", 0, DIM, .72f, .03f, .83f, .17f),
            b("PAUSE", "", Btn.START, DIM, .72f, .19f, .83f, .33f),
            b("RADIO", "LB", Btn.LB, BLUE, .295f, .56f, .405f, .76f),
            b("REWIND", "VIEW", Btn.BACK, BLUE, .295f, .79f, .405f, .985f),
            b("CAMERA", "RB", Btn.RB, BLUE, .595f, .56f, .705f, .76f),
            b("LOOK BACK", "R3", Btn.R3, BLUE, .595f, .79f, .705f, .985f),
            Ctl(Kind.DPAD, "MFD", "", 0, DIM, .415f, .55f, .585f, .99f),
        )
        if (!set.touchSteer) {
            c += Ctl(Kind.BRAKE, "BRAKE", "LT", 0, RED, .005f, .36f, .15f, .985f)
            c += Ctl(Kind.THROTTLE, "THROTTLE", "RT", 0, GREEN, .85f, .36f, .995f, .985f)
            c += b("DRS", "PIT LIMIT", Btn.Y, GREEN, .005f, .03f, .15f, .33f)
            c += b("ERS", "OVERTAKE", Btn.B, YELLOW, .85f, .03f, .995f, .33f)
            c += if (set.swapGears) down(.165f, .37f, .28f, .985f) else up(.165f, .37f, .28f, .985f)
            c += if (set.swapGears) up(.72f, .37f, .835f, .985f) else down(.72f, .37f, .835f, .985f)
        } else {
            c += Ctl(Kind.WHEEL, "STEER", "drag left or right", 0, BLUE, .005f, .36f, .285f, .985f)
            c += b("DRS", "PIT LIMIT", Btn.Y, GREEN, .005f, .03f, .08f, .33f)
            c += b("ERS", "OVERTAKE", Btn.B, YELLOW, .085f, .03f, .16f, .33f)
            c += down(.84f, .03f, .915f, .33f)
            c += up(.92f, .03f, .995f, .33f)
            c += Ctl(Kind.BRAKE, "BRAKE", "LT", 0, RED, .715f, .36f, .85f, .985f)
            c += Ctl(Kind.THROTTLE, "THROTTLE", "RT", 0, GREEN, .86f, .36f, .995f, .985f)
        }
        return c
    }

    private fun padPage(): List<Ctl> = listOf(
        Ctl(Kind.PAGE, "RACE", "driving page", 0, YELLOW, .40f, .03f, .49f, .17f),
        Ctl(Kind.SETTINGS, "SETTINGS", "", 0, DIM, .51f, .03f, .60f, .17f),
        Ctl(Kind.TRIG_L, "LT", "", 0, RED, .01f, .03f, .13f, .19f),
        b("LB", "", Btn.LB, BLUE, .14f, .03f, .26f, .19f),
        b("RB", "", Btn.RB, BLUE, .74f, .03f, .86f, .19f),
        Ctl(Kind.TRIG_R, "RT", "", 0, GREEN, .87f, .03f, .99f, .19f),
        Ctl(Kind.STICK_L, "L", "", 0, DIM, .01f, .23f, .20f, .64f),
        Ctl(Kind.DPAD, "", "", 0, DIM, .20f, .55f, .38f, .985f),
        Ctl(Kind.STICK_R, "R", "", 0, DIM, .61f, .56f, .79f, .985f),
        b("VIEW", "", Btn.BACK, DIM, .40f, .46f, .49f, .62f),
        b("MENU", "", Btn.START, DIM, .51f, .46f, .60f, .62f),
        b("L3", "", Btn.L3, DIM, .03f, .72f, .12f, .90f),
        b("R3", "", Btn.R3, DIM, .85f, .80f, .94f, .965f),
        b("Y", "", Btn.Y, YELLOW, .835f, .22f, .915f, .40f),
        b("X", "", Btn.X, BLUE, .755f, .40f, .835f, .58f),
        b("B", "", Btn.B, RED, .915f, .40f, .995f, .58f),
        b("A", "", Btn.A, GREEN, .835f, .58f, .915f, .76f),
    )

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        place()
        systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
    }

    private fun place() {
        val w = width.toFloat(); val h = height.toFloat()
        for (c in ctls) c.box.set(c.frac.left * w, c.frac.top * h, c.frac.right * w, c.frac.bottom * h)
    }

    // -------------------------------------------------------------- touch
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(e)
                val x = e.getX(i); val y = e.getY(i)
                val c = ctls.firstOrNull { it.box.contains(x, y) } ?: return true
                when (c.kind) {
                    Kind.PAGE -> { click(); race = !race; rebuild(); return true }
                    Kind.CENTRE -> { click(); onCentre(); return true }
                    Kind.SETTINGS -> { click(); onSettings(); return true }
                    Kind.BUTTON -> { click(); latch(c.bit) }
                    Kind.DPAD, Kind.TRIG_L, Kind.TRIG_R -> click()
                    else -> {}
                }
                touches[e.getPointerId(i)] = Touch(c, x, y)
            }
            MotionEvent.ACTION_MOVE -> for (k in 0 until e.pointerCount)
                touches[e.getPointerId(k)]?.let { it.x = e.getX(k); it.y = e.getY(k) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> touches.remove(e.getPointerId(i))
            MotionEvent.ACTION_CANCEL -> touches.clear()
        }
        apply()
        return true
    }

    private fun click() { if (set.clicks) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }

    /** Holds a quick tap long enough for the game to see it, even at 30 fps. */
    private fun latch(bit: Int) {
        latchBits = latchBits or bit
        postDelayed({ latchBits = latchBits and bit.inv(); sendBits() }, 60)
    }

    fun key(bit: Int, down: Boolean) {
        if (down) latch(bit)
        keyBits = if (down) keyBits or bit else keyBits and bit.inv()
        sendBits()
    }

    private fun sendBits() { pad.buttons = touchBits or keyBits or latchBits; links.poke() }

    fun releaseAll() {
        touches.clear()
        keyBits = 0
        latchBits = 0
        pad.lx = 0f
        apply()
    }

    private fun apply() {
        var bits = 0
        var lt = 0f; var rt = 0f
        var lx = 0f; var ly = 0f; var rx = 0f; var ry = 0f
        val reach = height * .17f
        for (t in touches.values) when (t.ctl.kind) {
            Kind.BUTTON -> bits = bits or t.ctl.bit
            Kind.BRAKE -> lt = maxOf(lt, pedal(t))
            Kind.THROTTLE -> rt = maxOf(rt, pedal(t))
            Kind.TRIG_L -> lt = 1f
            Kind.TRIG_R -> rt = 1f
            Kind.DPAD -> bits = bits or dpad(t)
            Kind.WHEEL -> lx = Steering.shape((t.x - t.x0) / (width * .12f), set)
            Kind.STICK_L, Kind.STICK_R -> {
                var x = (t.x - t.x0) / reach; var y = (t.y0 - t.y) / reach
                val d = hypot(x, y)
                if (d > 1f) { x /= d; y /= d }
                if (t.ctl.kind == Kind.STICK_L) { lx = x; ly = y } else { rx = x; ry = y }
            }
            else -> {}
        }
        touchBits = bits
        pad.lt = lt; pad.rt = rt
        pad.ly = ly; pad.rx = rx; pad.ry = ry
        if (!tiltSteers) pad.lx = lx
        sendBits()
    }

    /** Bottom of the pedal is 0, and everything in the top third is full travel. */
    private fun pedal(t: Touch): Float {
        if (set.onOffPedals) return 1f
        val r = t.ctl.box
        return ((r.bottom - r.height() * .08f - t.y) / (r.height() * .57f)).coerceIn(0f, 1f)
    }

    private fun dpad(t: Touch): Int {
        val r = t.ctl.box
        val x = t.x - r.centerX(); val y = t.y - r.centerY()
        if (hypot(x, y) < min(r.width(), r.height()) * .12f) return 0
        return when {
            abs(x) > abs(y) -> if (x > 0) Btn.RIGHT else Btn.LEFT
            else -> if (y > 0) Btn.DOWN else Btn.UP
        }
    }

    // ------------------------------------------------------------ drawing
    override fun onDraw(c: Canvas) {
        if (frame++ % 120 == 0) ip = Links.addresses()
        for (k in ctls) draw(c, k)
        if (race) drawDash(c) else drawPadStatus(c)
        postInvalidateOnAnimation()
    }

    private fun draw(c: Canvas, k: Ctl) {
        val r = k.box
        val h = height.toFloat()
        val rad = h * .028f
        val on = when (k.kind) {
            Kind.BUTTON -> pad.buttons and k.bit != 0
            Kind.TRIG_L -> pad.lt > 0; Kind.TRIG_R -> pad.rt > 0
            else -> false
        }
        when (k.kind) {
            Kind.DPAD -> { drawDpad(c, r); return }
            Kind.STICK_L -> { drawStick(c, k, pad.lx, pad.ly); return }
            Kind.STICK_R -> { drawStick(c, k, pad.rx, pad.ry); return }
            else -> {}
        }
        fill(c, r, rad, if (on) k.color else CARD)
        if (k.kind == Kind.THROTTLE || k.kind == Kind.BRAKE) {
            val v = if (k.kind == Kind.THROTTLE) pad.rt else pad.lt
            c.save()
            path.rewind(); path.addRoundRect(r, rad, rad, Path.Direction.CW); c.clipPath(path)
            p.color = k.color; c.drawRect(r.left, r.bottom - r.height() * v, r.right, r.bottom, p)
            c.restore()
            stroke(c, r, rad, k.color)
            text(c, "${(v * 100).toInt()}", r.centerX(), r.top + h * .12f, h * .085f, FG, bold)
            text(c, k.label, r.centerX(), r.bottom - h * .05f, h * .042f, FG, bold)
            return
        }
        if (k.kind == Kind.WHEEL) {
            stroke(c, r, rad, k.color)
            val x = r.centerX() + pad.lx * r.width() * .4f
            p.color = k.color; c.drawCircle(x, r.centerY(), h * .07f, p)
            text(c, k.sub, r.centerX(), r.bottom - h * .05f, h * .04f, DIM, normal)
            return
        }
        var edge = if (k.color == DIM) LINE else k.color
        if (k.bit == Btn.Y && race && dash.live) {          // DRS button follows the car
            if (dash.drsOn || dash.limiter) fill(c, r, rad, if (dash.limiter) YELLOW else GREEN)
            else if (!dash.drsAllowed) edge = LINE
        }
        stroke(c, r, rad, edge)
        val lit = on || (k.bit == Btn.Y && race && dash.live && (dash.drsOn || dash.limiter))
        val fg = if (lit) Color.BLACK else FG
        val big = k.label.length <= 3
        val size = min(if (big) h * .085f else h * .042f, r.width() / (k.label.length * .55f))
        val gap = if (k.sub.isEmpty()) 0f else h * .022f
        text(c, k.label, r.centerX(), r.centerY() + size * .36f - gap, size, fg, bold)
        if (k.sub.isNotEmpty()) text(c, k.sub, r.centerX(), r.centerY() + size * .36f + h * .03f, h * .032f, if (lit) Color.BLACK else DIM, normal)
    }

    private fun drawDpad(c: Canvas, r: RectF) {
        val s = min(r.width(), r.height()) * .96f
        val a = s * .34f
        val x = r.centerX(); val y = r.centerY(); val rad = height * .022f
        fun arm(bit: Int, l: Float, t: Float, rr: Float, b: Float, rot: Float) {
            tmp.set(l, t, rr, b)
            val on = pad.buttons and bit != 0
            fill(c, tmp, rad, if (on) FG else CARD); stroke(c, tmp, rad, LINE)
            c.save(); c.rotate(rot, tmp.centerX(), tmp.centerY())
            val q = s * .06f
            path.rewind(); path.moveTo(tmp.centerX(), tmp.centerY() - q); path.lineTo(tmp.centerX() + q, tmp.centerY() + q * .7f)
            path.lineTo(tmp.centerX() - q, tmp.centerY() + q * .7f); path.close()
            p.color = if (on) Color.BLACK else FG; c.drawPath(path, p); c.restore()
        }
        arm(Btn.UP, x - a / 2, y - s / 2, x + a / 2, y - a / 2, 0f)
        arm(Btn.RIGHT, x + a / 2, y - a / 2, x + s / 2, y + a / 2, 90f)
        arm(Btn.DOWN, x - a / 2, y + a / 2, x + a / 2, y + s / 2, 180f)
        arm(Btn.LEFT, x - s / 2, y - a / 2, x - a / 2, y + a / 2, 270f)
        if (race) text(c, "MFD", x, y + height * .012f, height * .035f, DIM, bold)
    }

    private fun drawStick(c: Canvas, k: Ctl, x: Float, y: Float) {
        val r = min(k.box.width(), k.box.height()) / 2 * .95f
        p.color = CARD; c.drawCircle(k.box.centerX(), k.box.centerY(), r, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = height * .004f; p.color = LINE
        c.drawCircle(k.box.centerX(), k.box.centerY(), r, p); p.style = Paint.Style.FILL
        val cx = k.box.centerX() + x * r * .5f; val cy = k.box.centerY() - y * r * .5f
        p.color = if (x != 0f || y != 0f) FG else LINE; c.drawCircle(cx, cy, r * .45f, p)
        text(c, k.label, cx, cy + height * .018f, height * .05f, if (x != 0f || y != 0f) Color.BLACK else FG, bold)
    }

    private fun statusText(): Pair<String, Int> {
        val l = links.link
        if (l == 0) return Pair("Waiting for F1 Receiver on the laptop", YELLOW)
        val ms = links.latencyMs
        return Pair(arrayOf("", "Wi-Fi", "USB", "Bluetooth")[l] + (if (ms >= 0) "  %.0f ms".format(ms) else ""), if (ms > 25) YELLOW else GREEN)
    }

    private fun drawPadStatus(c: Canvas) {
        val (t, col) = statusText()
        text(c, t, width * .5f, height * .28f, height * .04f, col, bold)
        if (links.link == 0 && ip.isNotEmpty()) text(c, "Phone IP  $ip", width * .5f, height * .35f, height * .036f, DIM, normal)
    }

    private fun drawDash(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val l = w * .295f; val r = w * .705f; val cx = w / 2
        // rev lights
        val n = 15; val step = (r - l) / n
        val lit = if (dash.live) dash.rev * n / 100f else 0f
        for (i in 0 until n) {
            p.color = if (i < lit) (if (i < 5) GREEN else if (i < 10) RED else BLUE) else CARD
            c.drawCircle(l + step * (i + .5f), h * .06f, h * .022f, p)
        }
        // steering
        tmp.set(l, h * .105f, r, h * .13f); fill(c, tmp, h * .012f, CARD)
        val x = cx + pad.lx * (r - l) / 2
        p.color = BLUE; c.drawRect(min(cx, x), h * .105f, maxOf(cx, x), h * .13f, p)
        p.color = FG; c.drawRect(cx - 2, h * .098f, cx + 2, h * .137f, p)

        val (st, col) = statusText()
        if (dash.live && links.link != 0) {
            val g = when (dash.gear) { -1 -> "R"; 0 -> "N"; else -> "${dash.gear}" }
            text(c, g, cx, h * .40f, h * .28f, if (dash.rev >= 95) BLUE else FG, bold)
            val a = l + (cx - l) * .42f; val b = r - (r - cx) * .42f
            text(c, "${dash.speed}", a, h * .26f, h * .105f, FG, bold)
            text(c, "km/h", a, h * .305f, h * .035f, DIM, normal)
            text(c, "P${dash.pos}   L${dash.lap}", a, h * .395f, h * .05f, FG, bold)
            text(c, time(dash.lapMs), b, h * .245f, h * .06f, FG, bold)
            text(c, "LAST  " + (if (dash.lastMs > 0) time(dash.lastMs) else "-"), b, h * .305f, h * .038f, DIM, normal)
            text(c, "ERS ${dash.ers}%", b, h * .365f, h * .04f, YELLOW, bold)
            tmp.set(b - w * .06f, h * .38f, b + w * .06f, h * .395f); fill(c, tmp, h * .007f, CARD)
            tmp.right = tmp.left + w * .12f * dash.ers / 100f; fill(c, tmp, h * .007f, YELLOW)
            text(c, st, cx, h * .485f, h * .034f, col, normal)
        } else {
            text(c, st, cx, h * .25f, h * .05f, col, bold)
            if (links.link == 0) {
                text(c, "Same Wi-Fi, USB tethering, or paired Bluetooth", cx, h * .32f, h * .038f, DIM, normal)
                if (ip.isNotEmpty()) text(c, "Phone IP  $ip", cx, h * .38f, h * .038f, DIM, normal)
            } else {
                text(c, "Connected to " + links.pcName, cx, h * .32f, h * .038f, DIM, normal)
                text(c, "For the dashboard, turn UDP Telemetry on in F1 25", cx, h * .38f, h * .036f, DIM, normal)
            }
            text(c, "Hold the phone like a wheel, then tap CENTRE", cx, h * .46f, h * .036f, FG, normal)
        }
    }

    private fun time(ms: Int) = "%d:%02d.%03d".format(ms / 60000, ms / 1000 % 60, ms % 1000)

    private fun fill(c: Canvas, r: RectF, rad: Float, color: Int) { p.style = Paint.Style.FILL; p.color = color; c.drawRoundRect(r, rad, rad, p) }

    private fun stroke(c: Canvas, r: RectF, rad: Float, color: Int) {
        p.style = Paint.Style.STROKE; p.strokeWidth = height * .004f; p.color = color
        c.drawRoundRect(r, rad, rad, p); p.style = Paint.Style.FILL
    }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, tf: Typeface) {
        p.typeface = tf; p.textSize = size; p.color = color; p.textAlign = Paint.Align.CENTER
        c.drawText(s, x, y, p)
    }

    companion object {
        private val BG = Color.parseColor("#0C0E12")
        private val CARD = Color.parseColor("#1A1D24")
        private val LINE = Color.parseColor("#3A404C")
        private val FG = Color.parseColor("#F2F4F8")
        private val DIM = Color.parseColor("#98A1B2")
        private val RED = Color.parseColor("#FF3B3B")
        private val GREEN = Color.parseColor("#2BD576")
        private val BLUE = Color.parseColor("#38A1FF")
        private val YELLOW = Color.parseColor("#FFC93C")
    }
}
