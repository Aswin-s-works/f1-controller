package com.aswin.f1controller

import android.content.Context

class Settings(c: Context) {
    private val sp = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun int(key: String, def: Int) = sp.getInt(key, def)
    private fun set(key: String, v: Int) = sp.edit().putInt(key, v).apply()

    /** Phone tilt, in degrees, that gives full steering lock. */
    @Volatile var lock = int("lock", 45); set(v) { field = v; set("lock", v) }
    /** 0 = linear, 100 = very soft around the centre. */
    @Volatile var curve = int("curve", 20); set(v) { field = v; set("curve", v) }
    @Volatile var smooth = int("smooth", 25); set(v) { field = v; set("smooth", v) }
    /** Cancels a dead zone inside the game, in percent. */
    @Volatile var antiDead = int("antiDead", 0); set(v) { field = v; set("antiDead", v) }
    @Volatile var rumble = int("rumble", 70); set(v) { field = v; set("rumble", v) }
    @Volatile var touchSteer = int("touchSteer", 0) == 1; set(v) { field = v; set("touchSteer", if (v) 1 else 0) }
    @Volatile var onOffPedals = int("onOffPedals", 0) == 1; set(v) { field = v; set("onOffPedals", if (v) 1 else 0) }
    @Volatile var swapGears = int("swapGears", 0) == 1; set(v) { field = v; set("swapGears", if (v) 1 else 0) }
    @Volatile var volumeGears = int("volumeGears", 1) == 1; set(v) { field = v; set("volumeGears", if (v) 1 else 0) }
    @Volatile var clicks = int("clicks", 1) == 1; set(v) { field = v; set("clicks", if (v) 1 else 0) }
}
