package com.tvspam.phone

import android.content.Context
import dadb.AdbKeyPair
import java.io.File

/** This app's adb identity, created on first use. */
object AdbKeys {
    @Synchronized
    fun load(context: Context): AdbKeyPair {
        val priv = File(context.filesDir, "adbkey")
        val pub = File(context.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub)
    }
}
