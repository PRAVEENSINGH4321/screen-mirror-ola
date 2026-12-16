package com.local.lanmirror.input

import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.util.Log

/**
 * Lightweight Binder IPC bridge between the main app process and the isolated :input
 * AccessibilityService process. Prevents swiping LanMirror from Recents from killing
 * RemoteControlAccessibilityService.
 */
class InputBridgeProvider : ContentProvider() {

    companion object {
        private const val TAG = "InputBridgeProvider"
        const val AUTHORITY = "com.local.lanmirror.inputbridge"
        private val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")

        private const val METHOD_PING = "ping"
        private const val METHOD_TOUCH = "touch"
        private const val METHOD_NAV = "nav"

        private const val ARG_ACTION = "action"
        private const val ARG_NORM_X = "norm_x"
        private const val ARG_NORM_Y = "norm_y"
        private const val RES_ACTIVE = "active"

        private val clientLock = Any()
        private var cachedClient: ContentProviderClient? = null

        fun isServiceActive(context: Context): Boolean {
            if (!RemoteControlAccessibilityService.isSettingEnabled(context)) {
                return false
            }
            val res = callBridge(context, METHOD_PING, null) ?: return false
            return res.getBoolean(RES_ACTIVE, false)
        }

        fun sendTouch(context: Context, action: Byte, normX: Float, normY: Float) {
            if (!RemoteControlAccessibilityService.isSettingEnabled(context)) return
            val args = Bundle(3).apply {
                putByte(ARG_ACTION, action)
                putFloat(ARG_NORM_X, normX)
                putFloat(ARG_NORM_Y, normY)
            }
            callBridge(context, METHOD_TOUCH, args)
        }

        fun sendNavAction(context: Context, action: Byte) {
            if (!RemoteControlAccessibilityService.isSettingEnabled(context)) return
            val args = Bundle(1).apply {
                putByte(ARG_ACTION, action)
            }
            callBridge(context, METHOD_NAV, args)
        }

        fun releaseClient() {
            synchronized(clientLock) {
                closeClientQuietly(cachedClient)
                cachedClient = null
            }
        }

        private fun callBridge(context: Context, method: String, extras: Bundle?): Bundle? {
            synchronized(clientLock) {
                for (attempt in 0..1) {
                    val client = getOrAcquireClient(context) ?: return null
                    try {
                        return client.call(method, null, extras)
                    } catch (_: DeadObjectException) {
                        closeClientQuietly(cachedClient)
                        cachedClient = null
                    } catch (t: Throwable) {
                        if (attempt == 1) {
                            Log.w(TAG, "Bridge call '$method' failed", t)
                        }
                        closeClientQuietly(cachedClient)
                        cachedClient = null
                    }
                }
                return null
            }
        }

        private fun getOrAcquireClient(context: Context): ContentProviderClient? {
            cachedClient?.let { return it }
            return try {
                val acquired = context.applicationContext.contentResolver
                    .acquireUnstableContentProviderClient(CONTENT_URI)
                cachedClient = acquired
                acquired
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to acquire InputBridgeProvider client", t)
                null
            }
        }

        private fun closeClientQuietly(client: ContentProviderClient?) {
            if (client == null) return
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    client.close()
                } else {
                    @Suppress("DEPRECATION")
                    client.release()
                }
            } catch (_: Throwable) {
            }
        }
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle(1)
        val service = RemoteControlAccessibilityService.instance
        when (method) {
            METHOD_PING -> {
                result.putBoolean(RES_ACTIVE, service != null)
            }

            METHOD_TOUCH -> {
                if (service != null && extras != null) {
                    val action = extras.getByte(ARG_ACTION, -1)
                    val normX = extras.getFloat(ARG_NORM_X, 0.5f)
                    val normY = extras.getFloat(ARG_NORM_Y, 0.5f)
                    service.injectTouch(action, normX, normY)
                }
                result.putBoolean(RES_ACTIVE, service != null)
            }

            METHOD_NAV -> {
                if (service != null && extras != null) {
                    val action = extras.getByte(ARG_ACTION, -1)
                    service.performNavAction(action)
                }
                result.putBoolean(RES_ACTIVE, service != null)
            }
        }
        return result
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
