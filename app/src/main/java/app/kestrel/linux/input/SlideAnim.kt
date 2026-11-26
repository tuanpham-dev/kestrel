package app.kestrel.linux.input

import android.animation.ValueAnimator
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.animation.DecelerateInterpolator
import java.util.WeakHashMap

/**
 * Moves a value of the picture (its lift, translationY, or its zoom, scale) smoothly: in step with Android's keyboard while
 * its own slide runs (the IME inset animation drives it), else over a short decelerating ValueAnimator (a cursor that
 * moved, a hardware keyboard, the key row). Only translationY and scale change per frame: no layout pass.
 */
class SlideAnim private constructor(private val view: View, private val get: () -> Float, private val set: (Float) -> Unit) {
    /** Where the value is going (what the guards compare against, not the half-way value on screen). */
    var target = get()
        private set
    private var from = target
    private var anim: ValueAnimator? = null
    private var inset = false
    /** How far the keyboard's own slide has got (0..1), for a retarget while it runs. */
    private var fraction = 0f
    /** The inset animation's end never came (its window went away, a lost callback): the value goes to the target. */
    private val insetGuard = Runnable { if (inset) end() }

    init {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { }
            override fun onViewDetachedFromWindow(v: View) { if (inset) end() }
        })
    }

    /** Go to [t]: at once while the picture is not on screen, else animated. */
    fun to(t: Float) {
        if (t == target) return
        target = t
        anim?.cancel(); anim = null
        if (!view.isAttachedToWindow || !view.isShown) { set(t); from = t; return }
        if (inset) {
            // onProgress carries it: from a start that makes the value on screen stay where it is at this fraction
            from = remap(get(), t, fraction)
            return
        }
        from = get()
        val a = ValueAnimator.ofFloat(0f, 1f).setDuration(DURATION)
        a.interpolator = DecelerateInterpolator(1.5f)
        a.addUpdateListener { set(lerp(from, t, it.animatedFraction)) }
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(p: android.animation.Animator) { cancelled = true }
            override fun onAnimationEnd(p: android.animation.Animator) { if (!cancelled) set(t) }
        })
        anim = a
        a.start()
    }

    private fun begin() {
        inset = true; fraction = 0f; anim?.cancel(); anim = null; from = get()
        view.removeCallbacks(insetGuard); view.postDelayed(insetGuard, INSET_TIMEOUT)
    }
    private fun progress(f: Float) { fraction = f; set(lerp(from, target, f)) }
    private fun end() { inset = false; fraction = 0f; view.removeCallbacks(insetGuard); set(target); from = target }

    companion object {
        const val DURATION = 230L
        /** The longest an inset animation may go without ending (Android's own run well under a second). */
        const val INSET_TIMEOUT = 2000L

        /**
         * The start point that puts the value [now] on screen at fraction [f] of a walk to [target]: the walk goes on from
         * there to the new target at the same fraction, with no jump. At the end of the walk the value is the target.
         */
        fun remap(now: Float, target: Float, f: Float): Float {
            val k = f.coerceIn(0f, 1f)
            return if (k >= 1f) target else (now - target * k) / (1f - k)
        }

        /** [from] to [to] at [f] (0..1, clamped). */
        fun lerp(from: Float, to: Float, f: Float): Float = from + (to - from) * f.coerceIn(0f, 1f)

        private val lifts = WeakHashMap<View, SlideAnim>()
        private val zooms = WeakHashMap<View, SlideAnim>()

        /** The lift (translationY) of [content]. */
        fun lift(content: View): SlideAnim = lifts.getOrPut(content) { SlideAnim(content, { content.translationY }, { content.translationY = it }) }

        /** The zoom (scaleX and scaleY, pivot set by the caller) of [content]. */
        fun zoom(content: View): SlideAnim = zooms.getOrPut(content) { SlideAnim(content, { content.scaleX }, { content.scaleX = it; content.scaleY = it }) }

        /**
         * Lets the keyboard's own slide drive the lift and zoom of [content] (API 30+) while [root] shows or hides it.
         * The end state is applied by the insets before the first frame, the progress then walks to it.
         */
        fun follow(root: View, content: View) {
            root.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                private fun ours(a: WindowInsetsAnimation) = a.typeMask and WindowInsets.Type.ime() != 0
                override fun onPrepare(a: WindowInsetsAnimation) { }
                override fun onStart(a: WindowInsetsAnimation, b: WindowInsetsAnimation.Bounds): WindowInsetsAnimation.Bounds {
                    if (ours(a)) { lift(content).begin(); zoom(content).begin() }
                    return b
                }
                override fun onProgress(insets: WindowInsets, running: MutableList<WindowInsetsAnimation>): WindowInsets {
                    running.firstOrNull { ours(it) }?.let { lift(content).progress(it.interpolatedFraction); zoom(content).progress(it.interpolatedFraction) }
                    return insets
                }
                override fun onEnd(a: WindowInsetsAnimation) { if (ours(a)) { lift(content).end(); zoom(content).end() } }
            })
        }
    }
}
