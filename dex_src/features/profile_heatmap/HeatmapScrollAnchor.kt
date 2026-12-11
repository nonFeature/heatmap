package non.feature.heatmap.profile

import kotlin.math.roundToInt

/** Right-visible position in the drawn year, independent of animated cell sizes. */
internal class HeatmapScrollAnchor {
    private var rightFraction = 1.0

    fun capture(scrollX: Int, viewport: Int, stripWidth: Int) {
        // A fitted year cannot express the user's earlier choice of dates.
        if (viewport <= 0 || stripWidth <= viewport) return
        val maxScroll = stripWidth - viewport
        val current = scrollX.coerceIn(0, maxScroll)
        // Re-reading our rounded/clamped restore must not turn it into a new choice.
        if (current == offset(viewport, stripWidth)) return
        rightFraction = (current.toDouble() + viewport) / stripWidth
    }

    fun offset(viewport: Int, stripWidth: Int): Int {
        val maxScroll = (stripWidth - viewport).coerceAtLeast(0)
        return (rightFraction * stripWidth - viewport).roundToInt().coerceIn(0, maxScroll)
    }

    fun clear() {
        rightFraction = 1.0
    }
}
