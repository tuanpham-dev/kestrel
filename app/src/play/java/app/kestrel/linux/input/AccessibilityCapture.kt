package app.kestrel.linux.input

import android.content.Context

/** The Google Play variant has no accessibility service. */
@Suppress("UNUSED_PARAMETER")
internal fun accessibilityCaptureOn(ctx: Context): Boolean = false
