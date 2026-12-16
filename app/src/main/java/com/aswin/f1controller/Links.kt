package com.aswin.f1controller

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Keeps all three links open at once; the PC receiver picks one.
 * 1 = Wi-Fi (UDP), 2 = USB (tethering, or adb), 3 = Bluetooth (RFCOMM).
 */
class Links(private val ctx: Context, private val pad: Pad, private val dash: Dash,
            private val onRumble: (Int, Int) -> Unit) {

    private class Stream(val link: Int, val out: OutputStream, val close: () -> Unit)
    private class Peer(val addr: InetSocketAddress, val link: Int)

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private var dirty = false
    @Volatile private var session = 0
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var tcp: ServerSocket? = null
    @Volatile private var bt: BluetoothServerSocket? = null
    @Volatile private var stream: Stream? = null
    @Volatile private var peer: Peer? = null
    @Volatile private var peerSeen = 0L
    @Volatile private var lastFeedback = 0L
    private val sentAt = LongArray(256)
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null

    @Volatile var latencyMs = -1f; private set
    @Volatile var pcName = ""; private set

    /** 0 when not connected, otherwise the link number. */
    val link: Int get() = if (SystemClock.elapsedRealtime() - lastFeedback > 1500) 0 else stream?.link ?: peer?.link ?: 0

    /** Send at once instead of waiting for the next tick. */
    fun poke() = lock.withLock { dirty = true; wake.signal() }

    fun start() {
        stop()
        val id = ++session
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        runCatching { wifiLock = wm.createWifiLock(mode, "f1c").apply { setReferenceCounted(false); acquire() } }
        runCatching { multicast = wm.createMulticastLock("f1c").apply { setReferenceCounted(false); acquire() } }
        worker("send", id) { sender(id) }
        worker("udp", id) { udpReader(id) }
        worker("usb", id) { tcpServer(id) }
        worker("bluetooth", id) { btServer(id) }
    }

    fun stop() {
        if (session == 0 && udp == null) return
        session++
        val u = udp; val p = peer; val s = stream
        udp = null; peer = null; stream = null; lastFeedback = 0
        thread {
            val bye = Protocol.bye()
            runCatching { if (u != null && p != null) repeat(3) { u.send(DatagramPacket(bye, bye.size, p.addr)) } }
            runCatching { s?.out?.write(byteArrayOf(bye.size.toByte()) + bye) }
            runCatching { s?.close?.invoke() }
            runCatching { u?.close() }
        }
        runCatching { tcp?.close() }; tcp = null
        runCatching { bt?.close() }; bt = null
        runCatching { wifiLock?.release() }
        runCatching { multicast?.release() }
    }

    private fun worker(name: String, id: Int, body: () -> Unit) = thread(name = name, isDaemon = true) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        while (session == id) {
            runCatching { body() }
            if (session == id) SystemClock.sleep(500)
        }
    }

    // ------------------------------------------------------------- sending
    private fun sender(id: Int) {
        val frame = ByteArray(Protocol.STATE_SIZE + 1)
        val data = ByteArray(Protocol.STATE_SIZE)
        var seq = 0
        while (session == id) {
            lock.withLock {
                if (!dirty) wake.awaitNanos(8_000_000)          // at least 125 times a second
                dirty = false
            }
            val s = stream
            val p = peer
            if (s == null && p == null) { SystemClock.sleep(20); continue }
            seq++
            sentAt[seq and 255] = System.nanoTime()
            Protocol.state(data, seq, pad, s?.link ?: p!!.link)
            if (s != null) {
                frame[0] = Protocol.STATE_SIZE.toByte()
                data.copyInto(frame, 1)
                try { s.out.write(frame); s.out.flush() } catch (_: Exception) { drop(s) }
                if (s.link == 3) SystemClock.sleep(4)            // keep the Bluetooth queue short
            } else {
                if (SystemClock.elapsedRealtime() - peerSeen > 3000) peer = null
                runCatching { udp?.send(DatagramPacket(data, data.size, p!!.addr)) }
            }
            SystemClock.sleep(2)
        }
    }

    private fun drop(s: Stream) {
        if (stream === s) stream = null
        runCatching { s.close() }
    }

    // ----------------------------------------------------------- receiving
    private fun feedback(d: ByteArray) {
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        b.position(4)
        val seq = b.int
        val age = b.short.toInt() and 0xffff
        val large = b.get().toInt() and 0xff
        val small = b.get().toInt() and 0xff
        val f = b.get().toInt()
        dash.gear = b.get().toInt()
        dash.speed = b.short.toInt() and 0xffff
        dash.rpm = b.short.toInt() and 0xffff
        dash.rev = b.get().toInt() and 0xff
        dash.ers = b.get().toInt() and 0xff
        dash.pos = b.get().toInt() and 0xff
        dash.lap = b.get().toInt() and 0xff
        dash.lapMs = b.int
        dash.lastMs = b.int
        dash.drsOn = f and 2 != 0
        dash.drsAllowed = f and 4 != 0
        dash.limiter = f and 8 != 0
        dash.live = f and 1 != 0
        lastFeedback = SystemClock.elapsedRealtime()
        // half of the round trip
        val ms = ((System.nanoTime() - sentAt[seq and 255]) / 1e6f - age) / 2f
        if (ms in 0f..500f) latencyMs = if (latencyMs < 0) ms else latencyMs * .9f + ms * .1f
        onRumble(large, small)
    }

    private fun udpReader(id: Int) {
        val u = DatagramSocket(null)
        try {
            u.reuseAddress = true
            u.broadcast = true
            runCatching { u.trafficClass = 0xB8 }               // ask the router for priority
            u.bind(InetSocketAddress(Protocol.UDP_PORT))
            udp = u
            val buf = ByteArray(256)
            while (session == id) {
                val p = DatagramPacket(buf, buf.size)
                u.receive(p)
                when (Protocol.kind(buf, p.length)) {
                    Protocol.BEACON -> if (p.length >= Protocol.BEACON_SIZE) beacon(buf, p)
                    Protocol.FEEDBACK -> if (p.length >= Protocol.FEEDBACK_SIZE && stream == null && p.socketAddress == peer?.addr) {
                        peerSeen = SystemClock.elapsedRealtime()
                        feedback(buf)
                    }
                }
            }
        } finally { u.close() }
    }

    private fun beacon(d: ByteArray, p: DatagramPacket) {
        val mode = d[4].toInt()
        val link = if (isUsb(p.address)) 2 else 1
        if (mode != 0 && mode != link) { if (peer?.addr == p.socketAddress) peer = null; return }
        val now = SystemClock.elapsedRealtime()
        val cur = peer
        if (cur == null || now - peerSeen > 1500 || link > cur.link) {
            peer = Peer(p.socketAddress as InetSocketAddress, link)
            latencyMs = -1f
            poke()
        }
        if (peer?.addr == p.socketAddress) {
            peerSeen = now
            pcName = String(d, 5, 16, Charsets.UTF_8).trimEnd('\u0000')
        }
    }

    /** USB tethering shows up as its own network card on the phone. */
    private fun isUsb(a: InetAddress): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().any { n ->
            USB_NAMES.any { n.name.startsWith(it) } && n.interfaceAddresses.any { ia ->
                ia.address is Inet4Address && sameNet(ia.address, a, ia.networkPrefixLength.toInt())
            }
        }
    }.getOrDefault(false)

    private fun sameNet(a: InetAddress, b: InetAddress, bits: Int): Boolean {
        if (b !is Inet4Address || bits <= 0) return false
        val x = ByteBuffer.wrap(a.address).int; val y = ByteBuffer.wrap(b.address).int
        return (x xor y) ushr (32 - bits) == 0
    }

    // --------------------------------------------------------- USB by adb
    private fun tcpServer(id: Int) {
        ServerSocket(Protocol.ADB_PORT, 1, InetAddress.getByName("127.0.0.1")).use { srv ->
            tcp = srv
            while (session == id) {
                val c = srv.accept()
                c.tcpNoDelay = true
                serve(Stream(2, c.getOutputStream()) { c.close() }, c.getInputStream(), "USB")
            }
        }
    }

    // ----------------------------------------------------------- Bluetooth
    private fun btServer(id: Int) {
        if (Build.VERSION.SDK_INT >= 31 &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        val ad = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
        if (!ad.isEnabled) return
        ad.listenUsingRfcommWithServiceRecord("F1 Controller", UUID.fromString(Protocol.BT_UUID)).use { srv ->
            bt = srv
            while (session == id) {
                val c = srv.accept()
                serve(Stream(3, c.outputStream) { c.close() }, c.inputStream, c.remoteDevice.name ?: "Bluetooth")
            }
        }
    }

    private fun serve(s: Stream, input: InputStream, name: String) {
        stream?.let { drop(it) }
        latencyMs = -1f
        pcName = name
        stream = s
        poke()
        try {
            val din = DataInputStream(input)
            while (stream === s) {
                val d = ByteArray(din.readUnsignedByte())
                din.readFully(d)
                if (Protocol.kind(d, d.size) == Protocol.FEEDBACK && d.size >= Protocol.FEEDBACK_SIZE) feedback(d)
            }
        } catch (_: Exception) {
        } finally { drop(s) }
    }

    companion object {
        private val USB_NAMES = listOf("rndis", "usb", "ncm")

        /** Addresses to show the user. */
        fun addresses(): String = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("swlan") || it.name.startsWith("ap") || USB_NAMES.any { u -> it.name.startsWith(u) }) }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().joinToString("  ") { it.hostAddress ?: "" }
        }.getOrDefault("")
    }
}
