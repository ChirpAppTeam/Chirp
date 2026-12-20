package cn.youzifeile.chirp

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.core.view.isVisible

/** Recents can keep a live surface resumed. Cover the activity and its dialogs when focus leaves the task. */
internal class TaskPreview(rootView: View, private val allowPreview: (Boolean) -> Unit) {
    private val decor = rootView as ViewGroup
    // Independent of the Compose tree, including during a paused or stopped composition.
    private val artwork = LayoutInflater.from(decor.context).inflate(R.layout.chirp_privacy_cover, decor, false)
    private val resize = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sizeArtwork() }
    private var checking = false
    private var active = true
    private var published = false
    private var closed = false
    private var welcome: View? = null
    private var darkMode: Boolean? = null
    private val watched = mutableSetOf<View>()
    private val hidden = mutableMapOf<View, HiddenWindow>()
    private val refresh = Runnable { update() }
    private val listener = ViewTreeObserver.OnWindowFocusChangeListener {
        update()
        // A dialog can be attaching or detaching during the focus transfer.
        decor.removeCallbacks(refresh)
        decor.post(refresh)
    }

    fun setDark(dark: Boolean) {
        if (darkMode == dark) return
        darkMode = dark
        val ctx = decor.context
        val sky = ctx.getColor(if (dark) R.color.chirp_welcome_sky_dark else R.color.chirp_welcome_sky_light)
        val surface = ctx.getColor(if (dark) R.color.chirp_canvas_dark else R.color.chirp_canvas_light)
        val ink = ctx.getColor(if (dark) R.color.chirp_icon_ink_dark else R.color.chirp_icon_ink_light)
        artwork.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(sky, surface, surface))
        val group = artwork as? ViewGroup
        for (i in 0 until (group?.childCount ?: 0)) {
            (group?.getChildAt(i) as? TextView)?.setTextColor(ink)
        }
        if (decor in hidden) decor.invalidate()
    }

    fun checkingOnWake(value: Boolean) {
        if (checking == value) return
        checking = value
        update()
    }

    fun setActive(value: Boolean) {
        active = value
        update()
    }

    private fun sizeArtwork() {
        fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        artwork.measure(exact(decor.width), exact(decor.height))
        artwork.layout(0, 0, decor.width, decor.height)
    }

    private fun publish(value: Boolean) {
        if (published == value) return
        published = value
        allowPreview(value)
    }

    // Each dialog has its own rendering surface. Never publish an earlier frame of any window.
    private inner class HiddenWindow(val root: View, val content: View) : Runnable {
        private val dim = (root.layoutParams as? WindowManager.LayoutParams)?.takeIf {
            root !== decor && it.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0
        }?.dimAmount
        private var committed = false
        val ready get() = committed && !content.isVisible

        private fun setDim(value: Float) {
            if (!root.isAttachedToWindow) return
            val params = root.layoutParams as WindowManager.LayoutParams
            params.dimAmount = value
            root.context.getSystemService(WindowManager::class.java).updateViewLayout(root, params)
        }

        fun hide() {
            content.visibility = View.INVISIBLE
            if (root === decor) {
                decor.overlay.add(artwork)
                sizeArtwork()
                decor.addOnLayoutChangeListener(resize)
            }
            // A dialog's dim layer belongs to WindowManager, outside its content view.
            if (dim != null) setDim(0f)
            root.viewTreeObserver.registerFrameCommitCallback(this)
            root.invalidate()
        }

        fun reveal() {
            if (!committed && root.viewTreeObserver.isAlive) root.viewTreeObserver.unregisterFrameCommitCallback(this)
            if (root === decor) {
                decor.removeOnLayoutChangeListener(resize)
                decor.overlay.remove(artwork)
            }
            if (dim != null) setDim(dim)
            content.visibility = View.VISIBLE
        }

        override fun run() {
            if (closed || hidden[root] !== this) return
            committed = true
            update()
        }
    }

    fun setWelcome(view: View?) {
        welcome = view
        update()
    }

    fun update() {
        if (closed) return
        val tokens = setOfNotNull((decor.layoutParams as? WindowManager.LayoutParams)?.token, decor.windowToken)
        val windows = WindowInspector.getGlobalWindowViews().filter {
            it === decor || (it.layoutParams as? WindowManager.LayoutParams)?.token in tokens
        }
        // The old window can receive focus loss before the new popup receives focus gain.
        // Ask WindowManager which of our windows owns focus during that handoff.
        val focused = active && windows.any { it.windowId?.isFocused == true }
        // Revoke capture before restoring even one window. This also handles a dialog
        // attaching between the activity's redraw and the frame commit callback.
        if (focused || windows.any { it !in hidden }) publish(false)
        for (view in windows) {
            if (watched.add(view)) view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            if (focused && (!checking || view === welcome)) hidden.remove(view)?.reveal()
            else if (view !in hidden) {
                val content = view.findViewById<View>(android.R.id.content) ?: (view as? ViewGroup)?.getChildAt(0) ?: continue
                if (content.isVisible) {
                    val cover = HiddenWindow(view, content)
                    hidden[view] = cover
                    cover.hide()
                }
            }
        }
        for (view in watched - windows.toSet()) unwatch(view)
        publish(!focused && decor in windows && windows.all { hidden[it]?.ready == true })
    }

    private fun unwatch(view: View) {
        watched.remove(view)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
        hidden.remove(view)?.reveal()
    }

    fun close() {
        closed = true
        publish(false)
        decor.removeCallbacks(refresh)
        welcome = null
        watched.toList().forEach(::unwatch)
    }
}
