package org.fossify.calendar.mo

import androidx.appcompat.app.AppCompatActivity
import org.fossify.calendar.R
import android.view.Gravity
import androidx.appcompat.app.AlertDialog
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.widget.*
import org.fossify.calendar.extensions.*
import org.fossify.calendar.databases.EventsDatabase
import java.security.KeyStore
import java.text.DateFormat
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.thread

internal object Vault {
    private const val alias = "mo_caldav"
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
        }.generateKey()
    }

    fun seal(password: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(password.toByteArray()), Base64.NO_WRAP)
    }

    fun open(token: String): String {
        val bytes = Base64.decode(token, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }
}

class AccountActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private var pending: TextView? = null
    private val reloadStatus = Runnable { if (!isDestroyed && !isFinishing) showStatus() }
    private var details: TextView? = null
    private val accent get() = getColor(R.color.mo_red)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        supportActionBar?.hide()
        styleBars()
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(48))
        }
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.mo_page))
        }
        val bar = FrameLayout(this)
        bar.addView(TextView(this).apply {
            text = "CalDAV账户"
            setTextColor(getColor(R.color.mo_main))
            textSize = 17f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
        }, FrameLayout.LayoutParams(-1, -1))
        bar.addView(TextView(this).apply {
            text = "返回"
            gravity = Gravity.CENTER_VERTICAL
            textSize = 17f
            setPadding(dp(8), 0, dp(16), 0)
            setTextColor(accent)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.mo_back, 0, 0, 0)
            setOnClickListener { back() }
        }, FrameLayout.LayoutParams(-2, -1))
        screen.addView(bar, LinearLayout.LayoutParams(-1, dp(52)))
        screen.addView(ScrollView(this).apply { addView(panel) }, LinearLayout.LayoutParams(-1, 0, 1f))
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val edges = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                androidx.core.view.WindowInsetsCompat.Type.displayCutout() or
                androidx.core.view.WindowInsetsCompat.Type.ime())
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
            insets
        }
        setContentView(screen)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
        render()
        account.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onDestroy() {
        panel.removeCallbacks(reloadStatus)
        account.unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }
    override fun onSharedPreferenceChanged(p: SharedPreferences, key: String?) {
        if (key == CLOUD_ACCOUNTS && !editingLogin && !working && !isDestroyed && !isFinishing) render()
        if ((key in listOf("status", "last", "details") || key?.startsWith("batch") == true) && !isDestroyed) {
            panel.removeCallbacks(reloadStatus)
            panel.postDelayed(reloadStatus, 100)
        }
    }

    private fun label(text: String, size: Int = 15) = TextView(this).also {
        it.text = text
        it.setTextColor(getColor(if (size > 17) R.color.mo_main else R.color.mo_hint))
        it.textSize = size.toFloat()
        it.setPadding(dp(10), dp(10), dp(10), dp(8))
        if (size > 17) it.setTypeface(null, Typeface.BOLD)
        it.setLineSpacing(dp(3).toFloat(), 1f)
        panel.addView(it)
    }

    private fun button(title: String, primary: Boolean = false, click: (Button) -> Unit): Button {
        val b = Button(this)
        b.text = title
        b.isAllCaps = false
        b.setOnClickListener { click(b) }
        b.backgroundTintList = null
        b.stateListAnimator = null
        b.elevation = 0f
        b.textSize = 17f
        b.minHeight = dp(52)
        b.setPadding(dp(12), dp(10), dp(12), dp(10))
        b.setTextColor(if (primary) Color.WHITE else accent)
        b.background = GradientDrawable().apply {
            setColor(if (primary) getColor(R.color.mo_red) else getColor(R.color.mo_card_surface))
            cornerRadius = dp(13).toFloat()
        }
        panel.addView(b, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        return b
    }

    private val batches = mutableMapOf<CloudBook, Button>()

    private fun showStatus() {
        if (editingLogin) return
        batches.forEach { (book, button) ->
            val count = account.getInt("batchCount:" + book.id, 0)
            button.visibility = if (count > 0) View.VISIBLE else View.GONE
            button.text = nameOf(book) + " · 核对待删除的" + count + "项日程"
        }
        details?.apply {
            text = account.getString("details", "").orEmpty()
            visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        pending?.let { row ->
            val books = account.cloudBooks()
            thread {
                val value = runCatching {
                    val db = EventsDatabase.getInstance(applicationContext)
                    books.sumOf { Sync(applicationContext, db, it.id, it.url, Dav("", "", it.url, server = checkNotNull(cloudOwner(it.id)).server)).pending() }
                }.getOrNull()
                runOnUiThread {
                    if (!isDestroyed && pending === row)
                        row.text = if (value == null) "暂时无法统计待同步变更" else "本机待同步  " + value + "项"
                }
            }
        }
        val last = account.getLong("last", 0)
        val message = account.getString("status", "").orEmpty()
        status.text = if (last == 0L) message else "$message\n上次同步  " + DateFormat.getDateTimeInstance().format(Date(last))
    }

    private fun review(book: CloudBook) {
        val id = book.id
        val key = account.getString("batch:$id", null) ?: return
        val count = account.getInt("batchCount:$id", 0)
        fun decide(action: String) {
            account.edit().putString("$action:$id", key).apply()
            SyncWorker.request(this, manual = true)
        }
        AlertDialog.Builder(this, R.style.MoPhoneDialog)
            .setMessage("在“" + nameOf(book) + "”中检测到" + count +
                "项本机删除。确认后会从服务器删除这些日程，并影响其他设备。若不是你的操作，请选择恢复。")
            .setPositiveButton("确认云端删除") { _, _ -> decide("approved") }
            .setNeutralButton("从云端恢复") { _, _ -> decide("restore") }
            .setNegativeButton("取消", null).showPhoneDialog("确认批量删除？")
    }

    private var editingLogin = false
    private var working = false
    private var generation = 0
    private var owners = emptyList<CloudAccount>()

    private fun back() {
        if (editingLogin && account.hasCloudAccounts) render() else finish()
    }

    private fun render() {
        generation++
        editingLogin = false
        panel.removeAllViews()
        pending = null
        details = null
        batches.clear()
        owners = account.cloudAccounts()
        if (owners.isEmpty()) {
            loginForm(null)
            return
        }
        val books = owners.flatMap { it.books }
        label("我的云日历", 28)
        label(owners.size.toString() + "个账户 · " + books.size + "个日历已启用双向同步", 14)
        owners.forEach { owner ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.mo_group)
                setPadding(dp(15), dp(13), dp(15), dp(4))
            }
            fun line(value: String, main: Boolean = false) = TextView(this).also {
                it.text = value
                it.textSize = if (main) 17f else 14f
                it.setTextColor(getColor(if (main) R.color.mo_main else R.color.mo_hint))
                if (main) it.setTypeface(null, Typeface.BOLD)
                it.setPadding(0, dp(3), 0, dp(3))
                card.addView(it)
            }
            line(owner.label, true)
            val mode = if (owner.syncAll) "全部同步" else "已选" + owner.books.size + "个"
            line(mode + "　" + owner.books.joinToString("、") { b ->
                b.name + if (b.id == config.defaultCalendarId) "（默认）" else ""
            })
            val actions = LinearLayout(this)
            fun action(title: String, click: (Button) -> Unit) {
                val b = Button(this).apply {
                    text = title
                    textSize = 15f
                    isAllCaps = false
                    minWidth = 0
                    setPadding(dp(5), 0, dp(5), 0)
                    setTextColor(accent)
                    setBackgroundResource(android.R.drawable.list_selector_background)
                    contentDescription = owner.user + "，" + title
                    setOnClickListener { if (!working) click(this) }
                }
                actions.addView(b, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            action("选择同步日历") { discover(it, owner.server, owner.user, null, false) }
            action("管理账户") { view ->
                choiceSheet(owner.label, listOf("测试连接", "更新密码", "断开此账户"), -1) {
                    when (it) {
                        0 -> discover(view, owner.server, owner.user, null, true)
                        1 -> loginForm(owner)
                        2 -> disconnect(view, owner)
                    }
                }
            }
            card.addView(actions)
            panel.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        button("＋  添加CalDAV账户") { loginForm(null) }
        val target = books.find { it.id == config.defaultCalendarId }
        val selectedName = target?.let { nameOf(it) } ?: "选择日历"
        button("默认日历　" + selectedName + "  ›") {
            pickDefault(books.map(::nameOf), books.indexOf(target)) { i ->
                chooseDefault(books[i].id)
                render()
            }
        }
        label("新建日程和小布转存都使用默认日历。添加账户不会替换已有的默认日历。", 13)
        button("立即同步", true) {
            account.edit().putString("status", "等待网络或后台任务…").apply()
            SyncWorker.request(this, manual = true)
        }
        status = label("")
        pending = label("正在统计本机变更…")
        details = label("", 14)
        for (book in books) batches[book] = button("") { review(book) }
        showStatus()
        showFrequency()
        button("同步诊断　›") { diagnostics() }
        label("两端同时修改时保留服务器版本，手机改动另存到“同步冲突（本机）”。", 13)
        button("添加月历与日程到桌面") { pinAgenda() }
        (panel.parent as? ScrollView)?.scrollTo(0, 0)
    }

    private fun nameOf(book: CloudBook) = owners.firstOrNull { a -> a.books.any { it.id == book.id } }
        ?.bookLabel(book, owners) ?: book.name

    private fun disconnect(view: Button, owner: CloudAccount) {
        val others = (owners - owner).flatMap { it.books }
        fun confirm(replacement: CloudBook?) {
            val note = if (replacement != null) "\n默认日历将改为“" + nameOf(replacement) + "”。" else ""
            AlertDialog.Builder(this, R.style.MoPhoneDialog)
                .setMessage("仅清除此账户的登录信息，保留离线副本和原显示设置。重新连接时会同步离线修改与删除。其他账户不受影响。" + note)
                .setNegativeButton("取消", null).setPositiveButton("断开") { _, _ ->
                    busy(view) {
                        disconnectCloud(owner, replacement?.id)
                        if (account.hasCloudAccounts) {
                            if (SyncFrequency.minutes(this) == 0) account.edit().putString("status", "等待手动同步").apply()
                            else SyncWorker.request(this)
                        }
                        runOnUiThread { if (!isDestroyed && !isFinishing) render() }
                    }
                }.showPhoneDialog("断开" + owner.user + "？")
        }
        if (owner.books.any { it.id == config.defaultCalendarId } && others.isNotEmpty())
            pickDefault(others.map(::nameOf), 0) { confirm(others[it]) }
        else confirm(null)
    }

    private fun loginForm(owner: CloudAccount?) {
        generation++
        editingLogin = true
        panel.removeAllViews()
        pending = null
        details = null
        batches.clear()
        label(if (owner != null) "更新密码" else "添加CalDAV账户", 27)
        label("登录后可只选部分日历，或同步这个账户下的全部可写日历。")
        label("服务器地址（HTTPS）", 14)
        val server = EditText(this).apply {
            hint = "CalDAV地址"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(owner?.server.orEmpty())
            isEnabled = owner == null
            isSingleLine = true
        }
        val user = EditText(this).apply { hint = "用户名"; isSingleLine = true; setText(owner?.user.orEmpty()); isEnabled = owner == null }
        val pass = EditText(this).apply {
            hint = "密码"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        val group = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.mo_group)
            dividerDrawable = getDrawable(R.drawable.mo_line)
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerPadding = dp(16)
        }
        listOf(server, user, pass).forEach {
            it.background = null
            it.setPadding(dp(16), 0, dp(16), 0)
            it.setTextColor(getColor(R.color.mo_main))
            it.setHintTextColor(getColor(R.color.mo_hint))
            it.textSize = 17f
            group.addView(it, LinearLayout.LayoutParams(-1, dp(52)))
        }
        panel.addView(group, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        status = label("")
        fun submit(view: Button, test: Boolean) {
            val url = runCatching { serverUrl(server.text.toString()) }.getOrNull()
            val name = user.text.toString().trim()
            val password = pass.text.toString()
            when {
                url == null -> status.text = "请输入有效的HTTPS服务器地址，不含用户名、密码或查询参数"
                name.isEmpty() || password.isEmpty() -> status.text = "请填写用户名和密码"
                else -> discover(view, url, name, password, test)
            }
        }
        button("登录并选择日历", true) { submit(it, false) }
        button("测试连接") { submit(it, true) }
        label("密码由Android密钥库加密，仅用于连接上方服务器。无需DAVx⁵或系统日历权限。", 13)
        if (account.hasCloudAccounts) button("取消") { render() } else showFrequency()
        (panel.parent as? ScrollView)?.scrollTo(0, 0)
    }

    private fun busy(view: Button, action: () -> Unit) {
        if (!view.isEnabled || working) return
        working = true
        val page = generation
        val buttons = (0 until panel.childCount).mapNotNull { panel.getChildAt(it) as? Button }
        buttons.forEach { it.isEnabled = false }
        thread {
            val result = runCatching(action)
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    working = false
                    buttons.forEach { it.isEnabled = true }
                    result.exceptionOrNull()?.let {
                        if (page != generation) return@let
                        val message = if (it is Exception) errorText(it) else "无法完成操作"
                        if (editingLogin) status.text = message
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun discover(view: Button, server: String, user: String, password: String?, test: Boolean) {
        val saved = account.cloudAccounts().find { it.matches(server, user) }
        val page = generation
        if (editingLogin) status.text = "正在查找日历…"
        else Toast.makeText(this, "正在查找日历…", Toast.LENGTH_SHORT).show()
        busy(view) {
            val secret = password ?: Vault.open(checkNotNull(saved).token)
            val choices = Dav(user, secret, server = server).discover()
            val writable = choices.filter { it.writable }
            val token = if (test || writable.isEmpty()) null else if (password != null) Vault.seal(password) else saved?.token
            runOnUiThread {
                if (isDestroyed || isFinishing || page != generation) return@runOnUiThread
                val missing = saved?.books.orEmpty().count { b -> writable.none { it.url == b.url } }
                val result = "连接正常，找到" + choices.size + "个日历，其中" + writable.size + "个可双向同步" +
                    if (missing > 0) "，已选日历中有" + missing + "个不可写或不可用" else ""
                if (editingLogin) status.text = result
                if (token == null) {
                    Toast.makeText(this, result, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                selectBooks(user, writable, saved, choices.size - writable.size) { selected, all ->
                    val removed = saved?.books.orEmpty().filter { b -> selected.none { it.url == b.url } }
                    val oldDefault = config.defaultCalendarId
                    val needsDefault = !account.hasCloudAccounts || removed.any { it.id == oldDefault }
                    fun confirm(primary: CollectionRef?) {
                        val note = buildString {
                            if (saved != null && password != null) append("将更新已有账户的登录信息。\n")
                            if (all) append("同步全部可写日历，今后新增的日历也会自动加入。")
                            else append("只同步选中的" + selected.size + "个日历。")
                            if (primary != null) append("\n新建日程和小布转存默认保存到“" + primary.name + "”。")
                            else append("\n保留当前默认日历。")
                            if (removed.isNotEmpty()) append("\n停止同步，保留离线副本和原显示设置\n" + removed.joinToString("、") { it.name })
                            append("\n重新启用的日历会同步离线修改与删除。")
                        }
                        AlertDialog.Builder(this, R.style.MoPhoneDialog).setMessage(note)
                            .setNegativeButton("取消", null).setPositiveButton("保存并同步") { _, _ ->
                                busy(view) {
                                    synchronized(SyncWorker.lock) {
                                        check(account.cloudAccounts().find { it.matches(server, user) } == saved)
                                        configureBooks(user, server, token, selected, primary, accent, all)
                                        SyncWorker.enable(this)
                                    }
                                    runOnUiThread { if (!isDestroyed && !isFinishing) render() }
                                }
                            }.showPhoneDialog("确认同步 · " + user)
                    }
                    if (needsDefault && selected.size > 1)
                        pickDefault(selected.map { collectionName(it, selected) }, 0) { confirm(selected[it]) }
                    else confirm(if (needsDefault) selected.first() else null)
                }
            }
        }
    }

    private fun collectionName(ref: CollectionRef, choices: List<CollectionRef>) =
        if (choices.count { it.name == ref.name } > 1) ref.name + " · " + android.net.Uri.parse(ref.url).lastPathSegment
        else ref.name

    private fun selectBooks(user: String, choices: List<CollectionRef>, saved: CloudAccount?, readOnly: Int,
                            next: (List<CollectionRef>, Boolean) -> Unit) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), 0, dp(18), 0)
        }
        fun option(title: String, checked: Boolean) = CheckBox(this).apply {
            text = title
            isChecked = checked
            textSize = 16f
            minHeight = dp(48)
            setTextColor(getColor(R.color.mo_main))
            buttonTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, getColor(R.color.mo_hint)))
            column.addView(this)
        }
        val all = option("同步全部日历", saved?.syncAll == true)
        all.setTypeface(null, Typeface.BOLD)
        column.addView(TextView(this).apply {
            text = "开启后自动加入新日历。关闭后只同步下方勾选的日历。" +
                if (readOnly > 0) "已略过" + readOnly + "个只读日历。" else ""
            setTextColor(getColor(R.color.mo_hint))
            textSize = 13f
            setPadding(dp(6), 0, dp(6), dp(10))
        })
        val boxes = choices.map { ref ->
            option(collectionName(ref, choices), all.isChecked || saved?.books?.any { it.url == ref.url } == true ||
                (saved == null && choices.size == 1))
        }
        all.setOnClickListener { boxes.forEach { it.isChecked = all.isChecked } }
        boxes.forEach { box -> box.setOnClickListener { if (!box.isChecked) all.isChecked = false } }
        val dialog = AlertDialog.Builder(this, R.style.MoPhoneDialog)
            .setView(ScrollView(this).apply { addView(column) })
            .setNegativeButton("取消", null)
            .setPositiveButton("下一步", null)
            .showPhoneDialog("选择同步日历 · " + user)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val selected = choices.filterIndexed { i, _ -> boxes[i].isChecked }
            if (selected.isEmpty()) Toast.makeText(this, "请至少选择一个日历", Toast.LENGTH_SHORT).show()
            else {
                dialog.dismiss()
                next(selected, all.isChecked)
            }
        }
    }

    private fun pickDefault(names: List<String>, selected: Int, save: (Int) -> Unit) {
        var index = selected.coerceAtLeast(0)
        AlertDialog.Builder(this, R.style.MoPhoneDialog)
            .setSingleChoiceItems(names.toTypedArray(), index) { _, i -> index = i }
            .setPositiveButton("确定") { _, _ -> save(index) }
            .setNegativeButton("取消", null).showPhoneDialog("新建日程的默认日历")
    }

    private fun diagnostics() {
        val app = applicationContext
        thread {
            val settings = app.account
            val interval = SyncFrequency.minutes(app)
            val job = runCatching { SyncPlan.current(app) }.getOrNull()
            val now = System.currentTimeMillis()
            val next = job?.nextScheduleTimeMillis ?: 0L
            val retry = SyncPlan.nextFailure(app, now)
            val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
            fun time(value: Long) = if (value <= 0 || value == Long.MAX_VALUE) "暂无记录" else format.format(Date(value))
            val upcoming = when {
                interval == 0 -> "仅手动"
                job?.state == androidx.work.WorkInfo.State.RUNNING -> "正在执行"
                SyncPlan.invalid(job, interval, now) || SyncPlan.excessiveLatency(app, job, interval) -> "排期异常，正在重新检查"
                next <= now -> "已到时间，等待联网或系统调度"
                else -> time(next)
            }
            SyncPlan.verify(app)
            val body = buildString {
                appendLine("同步频率　" + SyncFrequency.label(app))
                appendLine("下次定时检查　" + upcoming)
                if (retry != null) appendLine("失败后最早重试　" + time(retry))
                appendLine("上次尝试　" + time(settings.getLong("last", 0)))
                appendLine("上次成功　" + time(settings.getLong("lastSuccess", 0)))
                appendLine("上次耗时　" + settings.getLong("durationMs", 0) + " ms")
                appendLine("累计执行　" + settings.getLong("attemptCount", 0) + "次")
                if (settings.contains("scheduleRepair")) appendLine("排期修复　" + time(settings.getLong("scheduleRepair", 0)))
                append("\n时间为系统允许的最早执行时间，断网或省电可能推迟同步。")
            }
            runOnUiThread {
                if (!isDestroyed && !isFinishing) AlertDialog.Builder(this)
                    .setMessage(body).setPositiveButton("好", null).showPhoneDialog("同步诊断")
            }
        }
    }

    private fun showFrequency() {
        fun title() = "同步频率　" + SyncFrequency.label(this) + "  ›"
        lateinit var note: TextView
        button(title()) { row ->
            SyncFrequency.choose(this) {
                row.text = title()
                note.text = SyncFrequency.summary(this)
            }
        }
        note = label(SyncFrequency.summary(this), 14)
    }
}
