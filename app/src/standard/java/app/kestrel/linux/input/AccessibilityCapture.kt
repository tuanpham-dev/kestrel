package app.kestrel.linux.input

import android.content.ComponentName
import android.content.Context
import android.provider.Settings

/** Whether the user turned this app's accessibility service on: Android's list names exactly its component. */
internal fun accessibilityCaptureOn(ctx: Context): Boolean {
    val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
    val me = ComponentName(ctx, KeyCaptureService::class.java)
    return list.split(':').any { ComponentName.unflattenFromString(it) == me }
}
