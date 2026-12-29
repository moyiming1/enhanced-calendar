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
import android.view.View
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

internal fun Activity.setupIconSettings(binding: ActivitySettingsBinding) {
    val launcher = LauncherIcons.selected(this)
    val mask = NotificationIcon.selected(this)
    binding.scheduleIconImage.setImageResource(launcher.image)
    binding.moNotificationIcon.setImageResource(mask.image)
    binding.scheduleIconRow.contentDescription =
        "应用与通知图标，应用图标${launcher.title.substringAfter('　')}，通知图标${mask.title}"
    binding.scheduleIconRow.setOnClickListener {
        val ctx = this
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(4))
        }
        fun label(value: String, heading: Boolean) {
            content.addView(TextView(ctx).apply {
                text = value
                textSize = if (heading) 15f else 13f
                if (heading) setTypeface(null, Typeface.BOLD)
                setTextColor(getColor(if (heading) R.color.mo_main else R.color.mo_hint))
                setPadding(dp(6), dp(if (heading) 10 else 4), dp(6), dp(5))
            })
        }

        // Both groups stage their own selection. Cancel leaves both unchanged.
        fun <T> grid(items: List<T>, initial: T, notification: Boolean, title: (T) -> String, image: (T) -> Int): () -> T {
            val cards = mutableMapOf<T, View>()
            var pending = initial
            fun select(choice: T) {
                pending = choice
                cards.forEach { (icon, card) ->
                    val chosen = icon == choice
                    card.isSelected = chosen
                    card.background = GradientDrawable().apply {
                        cornerRadius = dp(13).toFloat()
                        setColor(getColor(if (chosen) R.color.mo_card_surface else R.color.mo_page))
                        if (chosen) setStroke(dp(2), getColor(R.color.mo_red))
                    }
                }
            }
            for (group in items.chunked(3)) {
                val row = LinearLayout(ctx)
                content.addView(row, LinearLayout.LayoutParams(-1, -2))
                repeat(3) { index ->
                    val params = LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(4),dp(4),dp(4),dp(4)) }
                    if (index >= group.size) {
                        row.addView(Space(ctx), params)
                    } else {
                        val icon = group[index]
                        val size = dp(if (notification) 28 else 48)
                        val card = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                            isFocusable = true
                            contentDescription = title(icon)
                            setPadding(dp(2), dp(12), dp(2), dp(10))
                            addView(ImageView(ctx).apply {
                                setImageResource(image(icon))
                                if (notification) setColorFilter(getColor(R.color.mo_notification_blue))
                            }, LinearLayout.LayoutParams(size, size))
                            addView(TextView(ctx).apply {
                                text = title(icon)
                                textSize = 13f
                                gravity = Gravity.CENTER
                                setTextColor(getColor(R.color.mo_main))
                                setPadding(0, dp(6), 0, 0)
                            })
                            setOnClickListener { select(icon) }
                        }
                        cards[icon] = card
                        row.addView(card, params)
                    }
                }
            }
            select(initial)
            return { pending }
        }

        label("应用图标", true)
        val icons = buildList {
            add(LauncherIcons.original)
            if (Build.VERSION.SDK_INT >= 33) add(LauncherIcons.dated(ctx))
            addAll(LauncherIcons.choices)
        }
        val selectedApp = grid(icons, LauncherIcons.selected(ctx), false, { it.title.substringAfter('　') }, { it.image })
        if (Build.VERSION.SDK_INT >= 33) label("动态日期每天零点更新。部分桌面可能延迟刷新或移除原位置的图标。", false)
        label("通知图标", true)
        val selectedMask = grid(NotificationIcon.entries, NotificationIcon.selected(ctx), true, { it.title }, { it.image })
        label("用于新提醒。状态栏颜色由系统决定，部分系统会显示应用图标。", false)
        AlertDialog.Builder(ctx, R.style.MoPhoneDialog)
            .setView(ScrollView(ctx).apply { addView(content) })
            .setNegativeButton("取消", null)
            .setPositiveButton("完成") { _, _ ->
                runCatching {
                    if (selectedApp() != launcher) LauncherIcons.apply(ctx, selectedApp())
                    selectedMask().save(ctx)
                }.onSuccess { setupIconSettings(binding) }
                    .onFailure { Toast.makeText(ctx, "未能切换图标，请稍后重试", Toast.LENGTH_LONG).show() }
            }
            .showPhoneDialog("应用与通知图标")
    }
}
