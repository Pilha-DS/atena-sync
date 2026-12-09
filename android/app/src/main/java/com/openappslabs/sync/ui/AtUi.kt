/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.sync.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.openappslabs.sync.R

/** Semantic tones for pills, dots and banners. */
enum class Tone { Neutral, Ok, Warning, Error, Accent, Info }

/**
 * Small Material 3-ish view kit for the native Android UI. Every screen builds
 * from these helpers, so spacing, radius, color and type hierarchy stay in one
 * place. Colors come from `colors.xml` tokens only.
 */
class AtUi(private val ctx: Activity) {

    // --- primitives ------------------------------------------------------

    fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        ctx.resources.displayMetrics
    ).toInt()

    fun color(@ColorRes id: Int): Int = ContextCompat.getColor(ctx, id)

    fun toneColor(tone: Tone): Int = when (tone) {
        Tone.Ok -> color(R.color.ok)
        Tone.Warning -> color(R.color.warning)
        Tone.Error -> color(R.color.danger)
        Tone.Accent, Tone.Info -> color(R.color.accent)
        Tone.Neutral -> color(R.color.text_muted)
    }

    @DrawableRes
    private fun tonePillDrawable(tone: Tone): Int = when (tone) {
        Tone.Ok -> R.drawable.bg_pill_ok
        Tone.Warning -> R.drawable.bg_pill_warn
        Tone.Error -> R.drawable.bg_pill_error
        Tone.Accent, Tone.Info -> R.drawable.bg_pill_accent
        Tone.Neutral -> R.drawable.bg_pill_neutral
    }

    fun icon(
        @DrawableRes id: Int,
        sizeDp: Int = 20,
        tint: Int = color(R.color.text_primary)
    ): ImageView = ImageView(ctx).apply {
        setImageResource(id)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        setColorFilter(tint, PorterDuff.Mode.SRC_IN)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    fun column(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    fun row(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun spacer(heightDp: Int, widthDp: Int = 0): View = View(ctx).apply {
        layoutParams = if (widthDp > 0 && heightDp <= 0) {
            LinearLayout.LayoutParams(dp(widthDp), 1)
        } else {
            LinearLayout.LayoutParams(if (widthDp > 0) dp(widthDp) else ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
        }
    }

    fun divider(insetDp: Int = 16): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).also {
            it.marginStart = dp(insetDp)
            it.marginEnd = dp(insetDp)
        }
        setBackgroundColor(color(R.color.outline))
    }

    // --- type ------------------------------------------------------------

    fun title(text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        includeFontPadding = false
    }

    fun subtitle(text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.text_muted))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    fun sectionTitle(text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun body(text: String, colorInt: Int = color(R.color.text_primary)): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(colorInt)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    fun muted(text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.text_muted))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    fun label(text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.text_muted))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        letterSpacing = 0.06f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun mono(text: String, sizeSp: Float = 12f): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
    }

    // --- containers ------------------------------------------------------

    fun card(
        @ColorRes background: Int = R.color.surface_elevated,
        paddingDp: Int = 16,
        cornerRadiusDp: Int = 16
    ): LinearLayout = column().apply {
        this.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(cornerRadiusDp).toFloat()
            setColor(color(background))
        }
        setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    /** Card with the standard surface + 1dp outline, matching desktop `AtCard`. */
    fun surfaceCard(paddingDp: Int = 16, radiusDp: Int = 16): LinearLayout {
        val view = column()
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color(R.color.surface))
            setStroke(dp(1), color(R.color.outline))
        }
        view.setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
        view.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return view
    }

    fun avatar(@DrawableRes id: Int, sizeDp: Int = 40, tint: Int = color(R.color.accent)): FrameLayout {
        val box = FrameLayout(ctx)
        box.layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        box.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(sizeDp / 3).toFloat()
            setColor(color(R.color.surface_elevated))
            setStroke(dp(1), color(R.color.outline))
        }
        box.addView(icon(id, sizeDp - 18, tint).also {
            it.layoutParams = FrameLayout.LayoutParams(dp(sizeDp - 18), dp(sizeDp - 18)).also { lp ->
                lp.gravity = Gravity.CENTER
            }
        })
        return box
    }

    // --- status ----------------------------------------------------------

    fun pill(text: String, tone: Tone = Tone.Neutral): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(toneColor(tone))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(9), dp(4), dp(9), dp(4))
        background = ContextCompat.getDrawable(ctx, tonePillDrawable(tone))
        includeFontPadding = false
    }

    fun dot(@ColorRes tint: Int, sizeDp: Int = 7): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color(tint))
        }
    }

    fun statusLine(text: String, tone: Tone): View = row().apply {
        addView(dot(if (tone == Tone.Ok) R.color.ok else if (tone == Tone.Error) R.color.danger else R.color.text_muted))
        addView(spacer(0, 8))
        addView(muted(text).also { it.setTextColor(toneColor(tone)) })
    }

    // --- buttons ---------------------------------------------------------

    private fun button(
        text: String,
        @DrawableRes background: Int,
        textColor: Int,
        enabled: Boolean,
        iconRes: Int?,
        onClick: () -> Unit
    ): LinearLayout {
        val bar = row().apply {
            gravity = Gravity.CENTER
            this.background = ContextCompat.getDrawable(ctx, background)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            isClickable = enabled
            isFocusable = enabled
            alpha = if (enabled) 1f else 0.5f
            contentDescription = text
            setOnClickListener { if (enabled) onClick() }
        }
        if (iconRes != null) {
            bar.addView(icon(iconRes, 17, textColor))
            bar.addView(spacer(0, 8))
        }
        bar.addView(TextView(ctx).apply {
            this.text = text
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        return bar
    }

    fun primaryButton(
        text: String,
        enabled: Boolean = true,
        @DrawableRes iconRes: Int? = null,
        onClick: () -> Unit
    ): LinearLayout = button(text, R.drawable.bg_button_primary, color(R.color.on_accent), enabled, iconRes, onClick)

    fun secondaryButton(
        text: String,
        enabled: Boolean = true,
        @DrawableRes iconRes: Int? = null,
        onClick: () -> Unit
    ): LinearLayout = button(text, R.drawable.bg_button_secondary, color(R.color.text_primary), enabled, iconRes, onClick)

    fun dangerButton(
        text: String,
        enabled: Boolean = true,
        @DrawableRes iconRes: Int? = null,
        onClick: () -> Unit
    ): LinearLayout = button(text, R.drawable.bg_button_danger, color(R.color.danger), enabled, iconRes, onClick)

    fun textButton(text: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.accent))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(6), dp(8), dp(6), dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun iconButton(
        @DrawableRes iconRes: Int,
        contentDesc: String,
        badge: Int = 0,
        onClick: () -> Unit
    ): FrameLayout {
        val box = FrameLayout(ctx)
        box.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        box.background = ContextCompat.getDrawable(ctx, R.drawable.bg_icon_button)
        box.contentDescription = contentDesc
        box.isClickable = true
        box.isFocusable = true
        box.setOnClickListener { onClick() }
        box.addView(icon(iconRes, 20).also {
            it.layoutParams = FrameLayout.LayoutParams(dp(20), dp(20)).also { lp ->
                lp.gravity = Gravity.CENTER
            }
        })
        if (badge > 0) {
            box.addView(TextView(ctx).apply {
                text = if (badge > 9) "9+" else "$badge"
                setTextColor(color(R.color.on_accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_badge)
                val lp = FrameLayout.LayoutParams(dp(17), dp(17))
                lp.gravity = Gravity.TOP or Gravity.END
                layoutParams = lp
            })
        }
        return box
    }

    // --- rows ------------------------------------------------------------

    fun kvRow(labelText: String, value: String, mono: Boolean = false): View = row().apply {
        setPadding(0, dp(4), 0, dp(4))
        addView(muted(labelText).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val valueView: TextView = if (mono) mono(value, 12f) else body(value).also {
            it.gravity = Gravity.END
            it.setTextColor(color(R.color.text_primary))
        }
        addView(valueView.also { it.gravity = Gravity.END; it.maxLines = 2 })
    }

    fun settingRow(
        @DrawableRes iconRes: Int,
        titleText: String,
        subtitleText: String? = null,
        trailingText: String? = null,
        onClick: (() -> Unit)? = null
    ): View = row().apply {
        setPadding(dp(14), dp(12), dp(14), dp(12))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        addView(avatar(iconRes, 36))
        addView(spacer(0, 12))
        addView(column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(body(titleText))
            if (!subtitleText.isNullOrBlank()) {
                addView(spacer(2))
                addView(subtitle(subtitleText))
            }
        })
        if (!trailingText.isNullOrBlank()) {
            addView(muted(trailingText).also { it.setPadding(0, 0, dp(8), 0) })
        }
        if (onClick != null) addView(icon(R.drawable.ic_chevron_right, 16, color(R.color.text_muted)))
    }

    fun emptyState(
        @DrawableRes iconRes: Int,
        titleText: String,
        hint: String
    ): View = column().apply {
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(28), dp(20), dp(28))
        addView(avatar(iconRes, 48, color(R.color.text_muted)).also {
            it.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).also { lp -> lp.gravity = Gravity.CENTER }
        })
        addView(spacer(12))
        addView(body(titleText).also {
            it.gravity = Gravity.CENTER
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        addView(spacer(4))
        addView(muted(hint).also { it.gravity = Gravity.CENTER })
    }

    fun note(text: String, tone: Tone = Tone.Neutral): View = row().apply {
        setPadding(dp(12), dp(10), dp(12), dp(10))
        val box = column()
        box.addView(muted(text).also { it.setTextColor(if (tone == Tone.Neutral) color(R.color.text_muted) else toneColor(tone)) })
        addView(icon(R.drawable.ic_info, 16, if (tone == Tone.Neutral) color(R.color.text_muted) else toneColor(tone)))
        addView(spacer(0, 10))
        addView(box.also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
    }

    // --- inputs ----------------------------------------------------------

    fun inputField(
        hintText: String,
        value: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        onChange: (String) -> Unit
    ): EditText = EditText(ctx).apply {
        hint = hintText
        setText(value)
        this.inputType = inputType
        setTextColor(color(R.color.text_primary))
        setHintTextColor(color(R.color.text_muted))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(dp(12), dp(11), dp(12), dp(11))
        background = ContextCompat.getDrawable(ctx, R.drawable.bg_field)
        isSingleLine = true
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = onChange(s?.toString().orEmpty())
        })
    }

    fun searchField(
        hintText: String,
        initial: String = "",
        onChange: (String) -> Unit
    ): LinearLayout {
        val wrapper = row().apply {
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_search)
            setPadding(dp(12), dp(2), dp(12), dp(2))
        }
        wrapper.addView(icon(R.drawable.ic_search, 17, color(R.color.text_muted)))
        wrapper.addView(spacer(0, 10))
        wrapper.addView(EditText(ctx).apply {
            hint = hintText
            setText(initial)
            setHintTextColor(color(R.color.text_muted))
            setTextColor(color(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, dp(10))
            background = null
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) = onChange(s?.toString().orEmpty())
            })
        })
        return wrapper
    }

    fun chip(text: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(if (selected) color(R.color.accent) else color(R.color.text_muted))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = ContextCompat.getDrawable(
            ctx,
            if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun switchRow(
        titleText: String,
        subtitleText: String,
        checked: Boolean,
        enabled: Boolean = true,
        onToggle: (Boolean) -> Unit
    ): View = row().apply {
        setPadding(0, dp(2), 0, dp(2))
        addView(column().apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(body(titleText))
            addView(spacer(2))
            addView(subtitle(subtitleText))
        })
        addView(android.widget.Switch(ctx).apply {
            isChecked = checked
            isEnabled = enabled
            setOnCheckedChangeListener { _, value -> onToggle(value) }
        })
    }

    // --- dialogs ---------------------------------------------------------

    fun dialog(titleText: String, build: (Dialog, LinearLayout) -> Unit): Dialog {
        val dialog = Dialog(ctx)
        val container = column().apply {
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_sheet)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        container.addView(this.body(titleText).also {
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        container.addView(spacer(10))
        build(dialog, container)
        val scroll = ScrollView(ctx).apply { addView(container) }
        dialog.setContentView(scroll)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        dialog.window?.attributes = dialog.window?.attributes?.apply { dimAmount = 0.6f }
        dialog.setOnShowListener {
            val width = (ctx.resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(240))
            dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        return dialog
    }

    fun confirm(
        titleText: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean,
        onConfirm: () -> Unit
    ) {
        val dialog = dialog(titleText) { holder, parent ->
            parent.addView(muted(message))
            parent.addView(spacer(14))
            val actions = row().apply { gravity = Gravity.END }
            val cancel = secondaryButton("Cancelar") { }
            val confirm = if (destructive) dangerButton(confirmLabel) { } else primaryButton(confirmLabel) { }
            actions.addView(cancel)
            actions.addView(spacer(0, 8))
            actions.addView(confirm)
            parent.addView(actions)
            cancel.setOnClickListener { holder.dismiss() }
            confirm.setOnClickListener {
                holder.dismiss()
                onConfirm()
            }
        }
    }

    fun toast(message: String) {
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    fun copyToClipboard(label: String, text: String) {
        val manager = ctx.getSystemService(ClipboardManager::class.java) ?: return
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("Copiado")
    }
}

/** Stretches a button/row to the card width (default layout params are wrap_content). */
fun <T : View> T.fillWidth(): T = apply {
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )
}
