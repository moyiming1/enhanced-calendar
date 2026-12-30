package org.fossify.calendar.mo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncHistoryTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun wrapsAtThirtyWithoutDroppingEqualTimestampsOrLosingOlderValidRows() {
        val store = ctx.getSharedPreferences("test_sync_history", 0)
        store.edit().clear().commit()
        try {
            assertTrue(SyncHistory.read(store).isEmpty())
            repeat(72) { n ->
                val entry = SyncRecord.cloud(456L, n.toLong(), Trigger.EDIT, Stats(pushed = n), false)
                SyncHistory.append(store, entry)
                assertEquals(minOf(n + 1, 30), SyncHistory.read(store).size)
            }
            assertEquals(31, store.all.size) // head plus 30 slots
            val rows = SyncHistory.read(ctx.getSharedPreferences("test_sync_history", 0))
            assertEquals((71L downTo 42L).toList(), rows.map { it.durationMs })
            assertEquals("日程变更", rows.first().source)
            store.edit().putString("9", "broken").commit()
            assertEquals(29, SyncHistory.read(store).size)
            SyncHistory.append(store, rows.first().copy(detail = "长".repeat(5000)))
            assertEquals(2048, SyncHistory.read(store).first().detail.length)
        } finally {
            store.edit().clear().commit()
        }
    }

    @Test fun cloudReportsKeepUsefulReasonsWithoutCopyingPrivateNotes() {
        val account = CloudAccount("https://private.example/", "secret-user", "secret-token",
            listOf(CloudBook(42L, "/private/", "工作")), false)
        val stats = syncAccounts(listOf(account)) { throw HttpFailure(401) }
        stats.issue("不应保存的会议名称", "无法表示该日程，已保留原件")
        val entry = SyncRecord.cloud(123L, 82L, Trigger.RETRY, stats, true)
        assertEquals(SyncOutcome.FAILED, entry.outcome)
        assertEquals("失败重试", entry.source)
        assertTrue(entry.detail.contains("登录失败") && entry.detail.contains("按同步间隔重试"))
        for (v in listOf("secret-user", "secret-token", "private.example", "不应保存的会议名称"))
            assertFalse(entry.detail.contains(v))
        assertEquals(SyncOutcome.SUCCESS, SyncRecord.cloud(12, 1, Trigger.EDIT, Stats(pushed = 1), true).outcome)
    }

    @Test fun actionableListIsBoundedAndClearsOnlyTheRepairedCalendar() {
        val store = ctx.getSharedPreferences("test_sync_issues", 0)
        try {
            val item = SyncIssue("title\n" + "a".repeat(90), "缺少开始时间")
            SyncIssues.save(store, 11, List(120) { item })
            SyncIssues.save(store, 12, listOf(SyncIssue("local", "invalid", 42)))
            val rows = SyncIssues.read(store, 11)
            assertEquals(SyncIssues.LIMIT, rows.size)
            assertTrue(rows.all { it.localId == null && it.title.length == 80 && '\n' !in it.title })
            SyncIssues.save(store, 11, emptyList())
            assertFalse(store.contains(SyncIssues.key(11)))
            assertEquals(42L, SyncIssues.read(store, 12).single().localId)
        } finally {
            store.edit().clear().commit()
        }
    }

    @Test fun triggerLabelsAndMixedResultsAreDistinct() {
        val stats = Stats(skipped = 1).apply { completedBooks = 1 }
        val entries = Trigger.entries.map { SyncRecord.cloud(100, 12, it, stats, true) }
        assertEquals(Trigger.entries.size, entries.map { it.source }.distinct().size)
        assertTrue(entries.all { it.outcome == SyncOutcome.PARTIAL && "跳过1项" in it.detail })
        assertTrue(entries.none { "已完成同步" in it.outcome.message })
    }
}
