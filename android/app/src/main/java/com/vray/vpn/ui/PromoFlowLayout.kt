package com.vray.vpn.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * Centered, RTL-aware wrapping flow container for the Telegram channel
 * button and zero or more panel-managed promo buttons.
 */
class PromoFlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    companion object {
        /** Marker used only by managed promo views that must be measured square. */
        val CIRCLE_SHAPE_TAG = Any()
    }

    private val horizontalGapPx = (8 * resources.displayMetrics.density).toInt()
    private val verticalGapPx = (8 * resources.displayMetrics.density).toInt()

    private class Row(
        val children: MutableList<View> = mutableListOf(),
        var width: Int = 0,
        var height: Int = 0
    )

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val availableWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        }

        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var maxRowWidth = 0
        var totalHeight = 0
        var curRowWidth = 0
        var curRowHeight = 0
        var rowCount = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue

            val lp = child.layoutParams ?: LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT
            )
            val cwSpec = if (lp.width > 0) {
                val targetW = if (availableWidth == Int.MAX_VALUE) lp.width else minOf(lp.width, availableWidth)
                MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY)
            } else if (availableWidth != Int.MAX_VALUE) {
                MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST)
            } else {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            }
            val chSpec = if (lp.height > 0) {
                MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
            } else {
                childHeightSpec
            }
            child.measure(cwSpec, chSpec)

            if (child.tag === CIRCLE_SHAPE_TAG) {
                // Keep circles square even when the flow row has less room than
                // the requested width: the effective side is min(width, height).
                val side = minOf(child.measuredWidth, child.measuredHeight, availableWidth)
                    .coerceAtLeast(0)
                val squareSpec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
                child.measure(squareSpec, squareSpec)
            } else if (availableWidth != Int.MAX_VALUE && child.measuredWidth > availableWidth) {
                child.measure(
                    MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.EXACTLY),
                    chSpec
                )
            }

            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (curRowWidth == 0) {
                curRowWidth = cw
                curRowHeight = ch
                rowCount++
            } else if (availableWidth != Int.MAX_VALUE &&
                curRowWidth + horizontalGapPx + cw > availableWidth
            ) {
                maxRowWidth = maxOf(maxRowWidth, curRowWidth)
                totalHeight += curRowHeight + verticalGapPx
                curRowWidth = cw
                curRowHeight = ch
                rowCount++
            } else {
                curRowWidth += horizontalGapPx + cw
                curRowHeight = maxOf(curRowHeight, ch)
            }
        }

        if (rowCount > 0) {
            maxRowWidth = maxOf(maxRowWidth, curRowWidth)
            totalHeight += curRowHeight
        }

        val desiredWidth = maxRowWidth + paddingLeft + paddingRight
        val desiredHeight = totalHeight + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val contentWidth = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        val rows = mutableListOf<Row>()
        var current = Row()

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue

            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (current.children.isEmpty()) {
                current.children.add(child)
                current.width = cw
                current.height = ch
            } else if (current.width + horizontalGapPx + cw > contentWidth) {
                rows.add(current)
                current = Row(mutableListOf(child), cw, ch)
            } else {
                current.children.add(child)
                current.width += horizontalGapPx + cw
                current.height = maxOf(current.height, ch)
            }
        }
        if (current.children.isNotEmpty()) rows.add(current)

        val isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        var rowTop = paddingTop

        for (row in rows) {
            val rowOffset = ((contentWidth - row.width) / 2).coerceAtLeast(0)
            if (!isRtl) {
                var x = paddingLeft + rowOffset
                for (child in row.children) {
                    val cy = rowTop + (row.height - child.measuredHeight) / 2
                    child.layout(x, cy, x + child.measuredWidth, cy + child.measuredHeight)
                    x += child.measuredWidth + horizontalGapPx
                }
            } else {
                var rightEdge = (r - l) - paddingRight - rowOffset
                for (child in row.children) {
                    val cy = rowTop + (row.height - child.measuredHeight) / 2
                    val leftEdge = rightEdge - child.measuredWidth
                    child.layout(leftEdge, cy, rightEdge, cy + child.measuredHeight)
                    rightEdge = leftEdge - horizontalGapPx
                }
            }
            rowTop += row.height + verticalGapPx
        }
    }
}
