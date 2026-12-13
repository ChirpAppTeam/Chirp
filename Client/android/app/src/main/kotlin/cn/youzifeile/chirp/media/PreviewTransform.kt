package cn.youzifeile.chirp.media

/** Scale relative to fit, and translate around the fingers, clamping the actual image rather than its letterbox. */
internal data class PreviewTransform(val zoom: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    fun move(width: Int, height: Int, imageWidth: Int, imageHeight: Int, factor: Float,
             dx: Float = 0f, dy: Float = 0f, focusX: Float = 0f, focusY: Float = 0f): PreviewTransform {
        if (width <= 0 || height <= 0 || imageWidth <= 0 || imageHeight <= 0 ||
            !factor.isFinite() || factor <= 0f || !dx.isFinite() || !dy.isFinite() ||
            !focusX.isFinite() || !focusY.isFinite()) return this
        val next = (zoom * factor).coerceIn(1f, 6f)
        if (next == 1f) return PreviewTransform()
        val fit = minOf(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        fun offset(current: Float, delta: Float, focus: Float, image: Int, window: Int): Float {
            val limit = ((image * fit * next - window) * .5f).coerceAtLeast(0f)
            if (limit == 0f) return 0f
            return (focus + (current - focus) * next / zoom + delta).coerceIn(-limit, limit)
        }
        return PreviewTransform(next, offset(x, dx, focusX, imageWidth, width), offset(y, dy, focusY, imageHeight, height))
    }
}
