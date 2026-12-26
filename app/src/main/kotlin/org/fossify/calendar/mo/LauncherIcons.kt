package org.fossify.calendar.mo

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import android.content.pm.PackageManager.DONT_KILL_APP
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AlertDialog
import org.fossify.calendar.R
import org.fossify.calendar.activities.SplashActivity
import org.fossify.calendar.databinding.ActivitySettingsBinding
import java.time.LocalDate

internal data class LauncherIcon(val suffix: String, val title: String, val image: Int) {
    val isDate get() = suffix.startsWith("Date")
    fun component(ctx: Context) = ComponentName(ctx, SplashActivity::class.java.name + "." + suffix)
}

internal object LauncherIcons {
    private const val DATE_CODE = "launcher_date"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mo_display", Context.MODE_PRIVATE)
    private fun code(day: LocalDate) = day.monthValue * 100 + day.dayOfMonth
    fun dynamic(ctx: Context) = prefs(ctx).getInt(DATE_CODE, 0) != 0

    // Resolve the resource from the alias itself, including in resource-shrunk builds.
    @Suppress("DEPRECATION")
    fun dated(ctx: Context, date: LocalDate = LocalDate.now()): LauncherIcon {
        val entry = LauncherIcon("Date" + code(date), "动态日期", 0)
        val info = ctx.packageManager.getActivityInfo(entry.component(ctx), PackageManager.MATCH_DISABLED_COMPONENTS)
        return entry.copy(image = info.iconResource)
    }

    // Keep the existing component name so upgrades preserve its launcher position.
    val original = LauncherIcon("Green", "蓝色月历", R.mipmap.ic_launcher)
    val choices = listOf(
        LauncherIcon("ScheduleA", "A　朱红日签", R.mipmap.schedule_launcher_a),
        LauncherIcon("ScheduleB", "B　冰蓝日签", R.mipmap.schedule_launcher_b),
        LauncherIcon("ScheduleC", "C　藏蓝红勾", R.mipmap.schedule_launcher_c),
        LauncherIcon("ScheduleD", "D　蓝山月影", R.mipmap.schedule_launcher_d)
    )

    // Read the enabled aliases from Android so restoring data or upgrading cannot
    // leave a stale preference claiming that a different icon is in use.
    @Suppress("DEPRECATION")
    fun active(ctx: Context): List<ComponentName> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(ctx.packageName)
        return ctx.packageManager.queryIntentActivities(intent, 0).mapNotNull {
            val info = it.activityInfo
            if (info.packageName == ctx.packageName && info.targetActivity == SplashActivity::class.java.name)
                ComponentName(ctx, info.name) else null
        }.distinct()
    }

    fun selected(ctx: Context): LauncherIcon {
        val enabled = active(ctx)
        if (enabled.any { it.className.startsWith(SplashActivity::class.java.name + ".Date") }) return dated(ctx)
        return choices.firstOrNull { it.component(ctx) in enabled } ?: original
    }

    @Synchronized
    fun apply(ctx: Context, icon: LauncherIcon) {
        require(icon == original || icon in choices || icon.isDate && Build.VERSION.SDK_INT >= 33)
        // Resolve again in case the chooser itself stayed open overnight.
        val next = if (icon.isDate) dated(ctx) else icon
        switchEntry(ctx, next)
        prefs(ctx).edit().putInt(DATE_CODE, if (next.isDate) next.suffix.drop(4).toInt() else 0).apply()
        AgendaWidget.armMidnight(ctx)
    }

    @Synchronized
    fun reconcile(ctx: Context, verify: Boolean = false) {
        val last = prefs(ctx).getInt(DATE_CODE, 0)
        if (last == 0 || Build.VERSION.SDK_INT < 33) return
        val today = LocalDate.now()
        if (!verify && last == code(today)) return
        try {
            switchEntry(ctx, dated(ctx, today))
            prefs(ctx).edit().putInt(DATE_CODE, code(today)).apply()
        } catch (error: Exception) {
            // Keep the existing launcher entry and the next scheduled midnight.
            android.util.Log.w("CalendarIcon", "Date refresh failed", error)
        }
    }

    private fun switchEntry(ctx: Context, icon: LauncherIcon) {
        val pm = ctx.packageManager
        val next = icon.component(ctx)
        val previous = active(ctx)
        if (previous == listOf(next)) return
        val changes = listOf(next to COMPONENT_ENABLED_STATE_ENABLED) +
            previous.filterNot { it == next }.map { it to COMPONENT_ENABLED_STATE_DISABLED }
        if (Build.VERSION.SDK_INT >= 33) {
            pm.setComponentEnabledSettings(changes.map { (name, state) ->
                PackageManager.ComponentEnabledSetting(name, state, DONT_KILL_APP)
            })
        } else {
            // Enable first so even an interruption cannot remove the last launcher entry.
            changes.forEach { (name, state) -> pm.setComponentEnabledSetting(name, state, DONT_KILL_APP) }
        }
    }
}

internal fun Activity.setupLauncherIcons(binding: ActivitySettingsBinding) {
    val ctx = this
    val current = LauncherIcons.selected(this)
    binding.scheduleIconImage.setImageResource(current.image)
    binding.scheduleIconName.text = current.title.substringAfter('　') + "  ›"
    binding.scheduleIconRow.setOnClickListener {
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
        }
        val options = mutableMapOf<LauncherIcon, LinearLayout>()
        var pending = current
        fun select(choice: LauncherIcon) {
            pending = choice
            options.forEach { (icon, card) ->
                val chosen = icon == pending
                card.isSelected = chosen
                card.background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(getColor(if (chosen) R.color.mo_card_surface else R.color.mo_page))
                    if (chosen) setStroke(dp(2), getColor(R.color.mo_red))
                }
            }
        }
        val dated = if (Build.VERSION.SDK_INT >= 33) LauncherIcons.dated(ctx) else null
        if (dated != null) {
            val card = LinearLayout(ctx).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                isFocusable = true
                contentDescription = "动态日期"
                addView(ImageView(ctx).apply { setImageResource(dated.image) },
                    LinearLayout.LayoutParams(dp(60), dp(60)))
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, 0, 0)
                    addView(TextView(ctx).apply {
                        text = "动态日期"
                        textSize = 16f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(getColor(R.color.mo_main))
                    })
                    addView(TextView(ctx).apply {
                        text = "每天零点更新应用图标"
                        textSize = 13f
                        setPadding(0, dp(4), 0, 0)
                        setTextColor(getColor(R.color.mo_hint))
                    })
                })
                setOnClickListener { select(dated) }
            }
            options[dated] = card
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(5),dp(5),dp(5),dp(5)) })
        }
        for (pair in LauncherIcons.choices.chunked(2)) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            content.addView(row, LinearLayout.LayoutParams(-1, -2))
            for (icon in pair) {
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    isFocusable = true
                    contentDescription = icon.title
                    setPadding(dp(4),dp(15),dp(4),dp(12))
                    val img = ImageView(ctx).apply { setImageResource(icon.image) }
                    addView(img, LinearLayout.LayoutParams(dp(65),dp(65)))
                    addView(TextView(ctx).apply {
                        text = icon.title
                        textSize = 14f
                        gravity = Gravity.CENTER
                        setTextColor(getColor(R.color.mo_main))
                        setTypeface(null, Typeface.BOLD)
                        setPadding(0, dp(8), 0, 0)
                    })
                    setOnClickListener { select(icon) }
                }
                options[icon] = card
                row.addView(card, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(5),dp(5),dp(5),dp(5)) })
            }
        }
        select(current)
        content.addView(TextView(ctx).apply {
            text = if (dated == null) "更换后桌面可能需要几秒钟刷新。"
                else "动态日期为试验功能。部分桌面可能延迟刷新，或移除原位置的图标。可在这里切回固定图标。"
            setTextColor(getColor(R.color.mo_hint))
            textSize = 13f
            setPadding(dp(6),dp(8),dp(6),0)
        })
        fun save(icon: LauncherIcon) {
            runCatching { LauncherIcons.apply(ctx, icon) }
                .onSuccess { setupLauncherIcons(binding) }
                .onFailure { Toast.makeText(ctx, "未能切换图标，请稍后重试", Toast.LENGTH_LONG).show() }
        }
        val panel = ScrollView(ctx).apply { addView(content) }
        AlertDialog.Builder(ctx, R.style.MoPhoneDialog)
            .setView(panel)
            .setNegativeButton("取消", null)
            .setPositiveButton("使用图标") { _, _ -> save(pending) }
            .apply {
                if (current != LauncherIcons.original)
                    setNeutralButton("恢复默认图标") { _, _ -> save(LauncherIcons.original) }
            }
            .showPhoneDialog("选择应用图标")
    }
}
