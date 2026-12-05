package app.dash.home

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

/** Full-screen app list. With a slot, the app tapped becomes that button's app. */
class AppDrawer(
    private val ctx: Context,
    private val scale: Float,
    assignFor: Slot?,
    private val onPick: (AppEntry) -> Unit,
    onClose: () -> Unit,
) {
    private fun u(v: Int): Int = max(1, (v * scale).roundToInt())

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

    val view = FrameLayout(ctx)
    private var items: List<AppEntry> = emptyList()
    private var disposed = false

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = convertView as? LinearLayout ?: LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(u(6), u(14), u(6), u(14))
                addView(ImageView(ctx), LinearLayout.LayoutParams(u(72), u(72)))
                addView(
                    ctx.label(u(16).toFloat(), Palette.INK, Fonts.regular).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(match, wrap).apply { topMargin = u(10) }
                )
            }
            val app = items[position]
            (cell.getChildAt(0) as ImageView).setImageBitmap(app.icon)
            (cell.getChildAt(1) as TextView).text = app.label
            return cell
        }
    }

    init {
        view.setBackgroundColor(Palette.DRAWER_BG)
        view.isClickable = true // keeps taps from reaching the home screen underneath

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(48), u(28), u(48), 0)
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val titles = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(
            ctx.label(u(34).toFloat(), Palette.INK, Fonts.light).apply {
                text = if (assignFor == null) "Apps" else "Choose the app for ${assignFor.title}"
            },
            LinearLayout.LayoutParams(match, wrap)
        )
        if (assignFor != null) {
            titles.addView(
                ctx.label(u(17).toFloat(), Palette.MUTED, Fonts.regular).apply {
                    text = "To change it later, hold the button."
                },
                LinearLayout.LayoutParams(match, wrap).apply { topMargin = u(6) }
            )
        }
        header.addView(titles, LinearLayout.LayoutParams(0, wrap, 1f))

        val close = FrameLayout(ctx).apply {
            background = ripple(oval(Palette.WHITE))
            isClickable = true
            contentDescription = "Close"
            setOnClickListener { onClose() }
            addView(ctx.tintedIcon(R.drawable.ic_close, Palette.INK), FrameLayout.LayoutParams(u(28), u(28), Gravity.CENTER))
        }
        header.addView(close, LinearLayout.LayoutParams(u(64), u(64)))
        col.addView(header, LinearLayout.LayoutParams(match, wrap))

        val status = ctx.label(u(18).toFloat(), Palette.MUTED, Fonts.regular).apply { text = "Loading apps…" }
        col.addView(status, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = u(24) })

        val grid = GridView(ctx).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = u(150)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            verticalSpacing = u(8)
            horizontalSpacing = u(8)
            selector = ripple(ColorDrawable(Palette.WHITE))
            clipToPadding = false
            setPadding(0, u(12), 0, u(24))
            adapter = this@AppDrawer.adapter
            setOnItemClickListener { _, _, position, _ -> onPick(items[position]) }
        }
        col.addView(grid, LinearLayout.LayoutParams(match, 0, 1f))
        view.addView(col, FrameLayout.LayoutParams(match, match))

        val iconPx = u(72)
        Thread {
            val list = Apps.load(ctx, iconPx)
            view.post {
                if (!disposed) {
                    items = list
                    status.visibility = View.GONE
                    adapter.notifyDataSetChanged()
                }
            }
        }.start()
    }

    fun dispose() {
        disposed = true
    }
}
