package com.aswin.f1controller

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Wire format. Must stay in step with receiver/f1_receiver.py. */
object Protocol {
    const val UDP_PORT = 47830
    const val ADB_PORT = 47832
    const val BT_UUID = "7d1f6a52-25f1-4c0e-9b1a-0f1c25c0a7e1"
    const val BEACON = 1
    const val FEEDBACK = 2
    const val STATE = 3
    const val BYE = 4
    const val STATE_SIZE = 22
    const val FEEDBACK_SIZE = 30
    const val BEACON_SIZE = 21

    fun kind(d: ByteArray, n: Int): Int =
        if (n >= 4 && d[0] == 'F'.code.toByte() && d[1] == 'C'.code.toByte() && d[2].toInt() == 1) d[3].toInt() else 0

    fun state(out: ByteArray, seq: Int, p: Pad, link: Int) {
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.put('F'.code.toByte()).put('C'.code.toByte()).put(1).put(STATE.toByte()).putInt(seq)
        b.putShort(p.buttons.toShort())
        b.put((p.lt * 255f + .5f).toInt().toByte()).put((p.rt * 255f + .5f).toInt().toByte())
        b.putShort(axis(p.lx)).putShort(axis(p.ly)).putShort(axis(p.rx)).putShort(axis(p.ry))
        b.put(link.toByte()).put(0)
    }

    fun bye(): ByteArray = byteArrayOf('F'.code.toByte(), 'C'.code.toByte(), 1, BYE.toByte())

    private fun axis(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
}

/** Xbox button bits. */
object Btn {
    const val UP = 0x1; const val DOWN = 0x2; const val LEFT = 0x4; const val RIGHT = 0x8
    const val START = 0x10; const val BACK = 0x20; const val L3 = 0x40; const val R3 = 0x80
    const val LB = 0x100; const val RB = 0x200; const val GUIDE = 0x400
    const val A = 0x1000; const val B = 0x2000; const val X = 0x4000; const val Y = 0x8000
}

/** What is being pressed right now. Written by the UI and sensor threads, read by the sender. */
class Pad {
    @Volatile var buttons = 0
    @Volatile var lt = 0f
    @Volatile var rt = 0f
    @Volatile var lx = 0f
    @Volatile var ly = 0f
    @Volatile var rx = 0f
    @Volatile var ry = 0f
}

/** Newest values from the game. */
class Dash {
    @Volatile var live = false
    @Volatile var drsOn = false
    @Volatile var drsAllowed = false
    @Volatile var limiter = false
    @Volatile var gear = 0
    @Volatile var speed = 0
    @Volatile var rpm = 0
    @Volatile var rev = 0
    @Volatile var ers = 0
    @Volatile var pos = 0
    @Volatile var lap = 0
    @Volatile var lapMs = 0
    @Volatile var lastMs = 0
}
