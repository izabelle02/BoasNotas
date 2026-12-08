package com.boasnotas.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.boasnotas.R
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

/** Janelinhas que abrem embaixo de um botão (como no GoodNotes). */
object Popovers {

    /** Mostra [content] num cartão embaixo de [anchor]. Some ao tocar fora. */
    fun show(anchor: View, content: View, widthDp: Int = 340): PopupWindow {
        val ctx = anchor.context
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.popover_bg)
            elevation = ctx.dp(10f)
            setPadding(ctx.dpi(16), ctx.dpi(14), ctx.dpi(16), ctx.dpi(16))
            addView(content)
        }
        val maxW = ctx.resources.displayMetrics.widthPixels - ctx.dpi(16)
        val w = minOf(ctx.dpi(widthDp), maxW)
        val popup = PopupWindow(card, w, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.elevation = ctx.dp(10f)
        popup.isOutsideTouchable = true
        popup.showAsDropDown(anchor, 0, ctx.dpi(4), Gravity.START)
        return popup
    }

    fun title(ctx: Context, text: String) = TextView(ctx).apply {
        this.text = text
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(R.color.text))
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, ctx.dpi(10))
    }

    fun label(ctx: Context, text: String) = TextView(ctx).apply {
        this.text = text
        textSize = 13f
        setTextColor(ctx.getColor(R.color.textSecondary))
        setPadding(0, ctx.dpi(10), 0, ctx.dpi(2))
    }

    /** Dois (ou mais) cartões lado a lado; só um fica marcado. */
    fun choice(ctx: Context, options: List<Pair<String, String>>, selected: Int, onPick: (Int) -> Unit): View {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val views = ArrayList<TextView>()
        options.forEachIndexed { i, (titleText, sub) ->
            val tv = TextView(ctx).apply {
                text = if (sub.isEmpty()) titleText else "$titleText\n$sub"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(ctx.getColor(R.color.text))
                setBackgroundResource(R.drawable.option_bg)
                setPadding(ctx.dpi(8), ctx.dpi(12), ctx.dpi(8), ctx.dpi(12))
                isSelected = i == selected
            }
            tv.setOnClickListener {
                views.forEach { it.isSelected = it === tv }
                onPick(i)
            }
            views.add(tv)
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = ctx.dpi(8)
            })
        }
        return row
    }

    /** Controle deslizante com o valor escrito ao lado. */
    fun slider(
        ctx: Context, from: Float, to: Float, step: Float, value: Float,
        format: (Float) -> String, onChange: (Float) -> Unit,
    ): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val valueText = TextView(ctx).apply {
            text = format(value)
            textSize = 13f
            minWidth = ctx.dpi(58)
            gravity = Gravity.END
            setTextColor(ctx.getColor(R.color.text))
        }
        val s = Slider(ctx).apply {
            valueFrom = from
            valueTo = to
            stepSize = step
            this.value = (((value - from) / step).roundToInt() * step + from).coerceIn(from, to)
            addOnChangeListener { _, v, _ ->
                valueText.text = format(v)
                onChange(v)
            }
        }
        row.addView(s, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valueText)
        return row
    }

    fun switch(ctx: Context, text: String, value: Boolean, onChange: (Boolean) -> Unit) = MaterialSwitch(ctx).apply {
        this.text = text
        textSize = 14f
        isChecked = value
        setOnCheckedChangeListener { _, c -> onChange(c) }
    }

    /** As 132 cores da grade: uma linha de cinzas + 10 tons de 12 cores. */
    val gridColors: IntArray by lazy {
        val out = ArrayList<Int>()
        for (i in 0 until 12) {
            val v = (255 - i * 255f / 11).roundToInt()
            out.add(Color.rgb(v, v, v))
        }
        val hues = floatArrayOf(195f, 215f, 245f, 275f, 315f, 350f, 8f, 25f, 40f, 54f, 70f, 100f)
        val lightness = floatArrayOf(0.16f, 0.25f, 0.34f, 0.43f, 0.52f, 0.62f, 0.71f, 0.80f, 0.88f, 0.94f)
        for (l in lightness) for (h in hues) {
            out.add(ColorUtils.HSLToColor(floatArrayOf(h, if (l > 0.85f) 0.85f else 0.92f, l)))
        }
        out.toIntArray()
    }

    /**
     * Paleta de cores: recentes no topo, grade de cores e (se [withOpacity]) a opacidade.
     * [onPick] recebe a cor já com a opacidade.
     */
    fun colorPalette(
        ctx: Context, current: Int, recents: List<Int>, withOpacity: Boolean, onPick: (Int) -> Unit,
    ): View {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var alpha = if (withOpacity) Color.alpha(current) else 255
        var base = current or (0xFF shl 24)
        val cell = ctx.dpi(25)

        val allSwatches = ArrayList<View>()
        fun pick(c: Int) {
            base = c or (0xFF shl 24)
            onPick(ColorUtils.setAlphaComponent(base, alpha))
        }

        if (recents.isNotEmpty()) {
            box.addView(label(ctx, "Recentes"))
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            recents.take(9).forEach { c ->
                val sw = SwatchView(ctx, c or (0xFF shl 24))
                sw.isSelected = (c or (0xFF shl 24)) == base
                sw.setOnClickListener {
                    allSwatches.forEach { it.isSelected = false }
                    sw.isSelected = true
                    pick(c)
                }
                allSwatches.add(sw)
                row.addView(sw)
            }
            box.addView(row)
        }

        box.addView(label(ctx, "Cores"))
        val grid = GridLayout(ctx).apply { columnCount = 12 }
        gridColors.forEach { c ->
            val v = object : View(ctx) {
                override fun setSelected(selected: Boolean) {
                    super.setSelected(selected)
                    foreground = if (selected) ctx.getDrawable(R.drawable.cell_selected) else null
                }
            }
            v.setBackgroundColor(c)
            v.isSelected = c == base
            v.setOnClickListener {
                allSwatches.forEach { it.isSelected = false }
                v.isSelected = true
                pick(c)
            }
            allSwatches.add(v)
            grid.addView(v, GridLayout.LayoutParams().apply { width = cell; height = cell })
        }
        box.addView(grid)

        if (withOpacity) {
            box.addView(label(ctx, "Opacidade"))
            box.addView(
                slider(ctx, 10f, 100f, 5f, alpha * 100f / 255f, { "${it.roundToInt()}%" }) { v ->
                    alpha = (v * 255f / 100f).roundToInt().coerceIn(20, 255)
                    onPick(ColorUtils.setAlphaComponent(base, alpha))
                },
            )
        }
        return box
    }
}
