package cn.youzifeile.chirp

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible

/** Recents can keep a live surface resumed. Cover the activity and its dialogs when focus leaves the task. */
internal class TaskPreview(private val decor: View) {
    private val artwork = requireNotNull(ContextCompat.getDrawable(decor.context, R.drawable.chirp_privacy_cover))
    private val resize = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        artwork.setBounds(0, 0, decor.width, decor.height)
    }
    private var checking = false
    private var closed = false
    private var welcome: View? = null
    private val watched = mutableSetOf<View>()
    private val hidden = mutableMapOf<View, View>()
    private val refresh = Runnable { update() }
    private val listener = ViewTreeObserver.OnWindowFocusChangeListener {
        update()
        // A dialog can be attaching or detaching during the focus transfer.
        decor.removeCallbacks(refresh)
        decor.post(refresh)
    }

    fun checkingOnWake(value: Boolean) {
        if (checking == value) return
        checking = value
        update()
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
        val focused = windows.any { it.windowId?.isFocused == true }
        for (view in windows) {
            if (watched.add(view)) view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            if (focused && (!checking || view === welcome)) reveal(view)
            else if (view !in hidden) {
                val content = view.findViewById<View>(android.R.id.content) ?: (view as? ViewGroup)?.getChildAt(0) ?: continue
                if (content.isVisible) {
                    hidden[view] = content
                    content.visibility = View.INVISIBLE
                    if (view === decor) {
                        artwork.setBounds(0, 0, view.width, view.height)
                        view.overlay.add(artwork)
                        view.addOnLayoutChangeListener(resize)
                    }
                }
            }
        }
        for (view in watched - windows.toSet()) unwatch(view)
    }

    private fun reveal(view: View) {
        val content = hidden.remove(view) ?: return
        if (view === decor) {
            view.removeOnLayoutChangeListener(resize)
            view.overlay.remove(artwork)
        }
        content.visibility = View.VISIBLE
    }

    private fun unwatch(view: View) {
        watched.remove(view)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
        reveal(view)
    }

    fun close() {
        closed = true
        decor.removeCallbacks(refresh)
        welcome = null
        watched.toList().forEach(::unwatch)
    }
}
