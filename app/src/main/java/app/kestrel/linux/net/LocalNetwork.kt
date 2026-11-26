package app.kestrel.linux.net

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.RequiresApi

/**
 * The local-network permission: a runtime permission from Android 17 (API 37) on, in the nearby-devices group, for
 * apps that target 37 (Kestrel does); below 37 it does not exist. Documentation:
 * https://developer.android.com/privacy-and-security/local-network-permission
 */
object LocalNetwork {
    /** Whether this Android asks for the permission at all. */
    fun needed(sdk: Int): Boolean = sdk >= 37

    enum class Ask { NO, ASK }

    /** Whether a desktop start asks: only where the permission exists, is not granted, and was never asked for. */
    fun decide(sdk: Int, granted: Boolean, askedBefore: Boolean): Ask = if (needed(sdk) && !granted && !askedBefore) Ask.ASK else Ask.NO

    private const val ASKED = "localnet_asked"

    /** Asked once per install, whatever the answer: after a denial the user allows it in Android's settings. */
    fun askedBefore(c: Context): Boolean = c.getSharedPreferences("desktop", Context.MODE_PRIVATE).getBoolean(ASKED, false)

    fun markAsked(c: Context) = c.getSharedPreferences("desktop", Context.MODE_PRIVATE).edit().putBoolean(ASKED, true).apply()

    // Things that exist only from Android 17. They live in a class of their own and are touched only behind
    // `needed(Build.VERSION.SDK_INT)`, so no class an older Android loads names a missing constant.
    @RequiresApi(37)
    internal object Api37 {
        fun permission(): String = Manifest.permission.ACCESS_LOCAL_NETWORK

        fun granted(a: Activity): Boolean = a.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED

        fun request(a: Activity, code: Int) = a.requestPermissions(arrayOf(permission()), code)
    }
}
