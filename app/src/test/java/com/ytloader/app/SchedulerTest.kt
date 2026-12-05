package com.ytloader.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SchedulerTest {
    @Test fun overdueIncludesMissedAndExactlyDueButNotFutureOrPaused() {
        val now = 10_000L
        val past = task("past", now - 1)
        val due = task("due", now)
        val future = task("future", now + 1)
        val immediate = task("immediate", 0)
        val paused = task("paused", now - 1).copy(status = Status.PAUSED)
        val done = task("done", now - 1).copy(status = Status.DONE)
        assertEquals(listOf(past, due), Scheduler.overdue(listOf(past, due, future, immediate, paused, done), now))
    }

    @Test fun android15BootRequiresTapButOlderBootAndPackageReplacementDoNot() {
        assertFalse(Scheduler.bootRequiresTap(34, boot = true))
        assertTrue(Scheduler.bootRequiresTap(35, boot = true))
        assertTrue(Scheduler.bootRequiresTap(36, boot = true))
        assertFalse(Scheduler.bootRequiresTap(35, boot = false))
    }

    @Test fun overdueScheduleIsClaimableWhenAppOpens() {
        val task = task("overdue-claim", System.currentTimeMillis() - 60_000)
        DownloadRepo.restore(task)
        try {
            assertEquals(1, DownloadRepo.claimableNowCount { it.id == task.id })
            assertEquals(task.id, DownloadRepo.claimNext { it.id == task.id }!!.id)
            assertEquals(0, DownloadRepo.claimableNowCount { it.id == task.id })
        } finally { DownloadRepo.remove(task.id) }
    }

    private fun task(id: String, start: Long) = DownloadTask(
        id = id, url = "https://example.com/$id", title = id, thumbnail = null,
        platform = "Web", quality = "480p", selector = "b", audioOnly = false, startAt = start,
    )
}
