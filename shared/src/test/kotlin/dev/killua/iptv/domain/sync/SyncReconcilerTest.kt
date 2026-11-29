package dev.killua.iptv.domain.sync

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.userdata.MarkRecord
import dev.killua.iptv.domain.userdata.ProgressRecord
import dev.killua.iptv.domain.userdata.RemovedRecord
import dev.killua.iptv.domain.userdata.UserDataExport
import dev.killua.iptv.domain.userdata.WatchlistRecord
import org.junit.Test

class SyncReconcilerTest {

    private val account = "ab".repeat(32)
    private val phone = "device-phone-0001"
    private val laptop = "device-laptop-0002"
    private val desk = "device-desk-0003"

    private fun data(
        progress: List<ProgressRecord> = emptyList(),
        films: List<MarkRecord> = emptyList(),
        series: List<MarkRecord> = emptyList(),
        saved: List<WatchlistRecord> = emptyList(),
        recent: List<MarkRecord> = emptyList(),
        deviceId: String? = null,
        removed: List<RemovedRecord> = emptyList(),
    ) = UserDataExport(
        exportedAtEpochMillis = 1,
        accountFingerprint = account,
        watchProgress = progress,
        movieFavorites = films,
        seriesFavorites = series,
        watchlist = saved,
        recentChannels = recent,
        deviceId = deviceId,
        removed = removed,
    )

    private fun film(id: String, at: Long) = MarkRecord(id, at)
    private fun position(id: String, ms: Long, at: Long, type: String = "movie", series: String? = null) =
        ProgressRecord(type, id, ms, 7_200_000, completed = false, updatedAtEpochMillis = at, seriesId = series)

    private fun sync(
        local: UserDataExport,
        previous: UserDataExport? = null,
        remotes: List<UserDataExport> = emptyList(),
        device: String = phone,
        now: Long = 10_000,
    ) = SyncReconciler.reconcile(local, previous, remotes, device, now)

    @Test
    fun `a first sync with nobody else uploads what is here and changes nothing`() {
        val local = data(films = listOf(film("1", 100)))
        val result = sync(local)
        assertThat(result.changes.isEmpty).isTrue()
        assertThat(result.upload.movieFavorites).containsExactly(film("1", 100))
        assertThat(result.upload.deviceId).isEqualTo(phone)
        assertThat(result.upload.accountFingerprint).isEqualTo(account)
    }

    @Test
    fun `a favourite set on another device arrives here`() {
        val result = sync(data(), remotes = listOf(data(films = listOf(film("7", 200)), deviceId = laptop)))
        assertThat(result.changes.movieFavorites).containsExactly(film("7", 200))
        assertThat(result.upload.movieFavorites).containsExactly(film("7", 200))
    }

    @Test
    fun `something removed here since the last sync is written down as removed, dated now`() {
        val previous = data(films = listOf(film("1", 100), film("2", 100)), deviceId = phone)
        val result = sync(data(films = listOf(film("2", 100))), previous = previous, now = 5_000)
        assertThat(result.upload.movieFavorites).containsExactly(film("2", 100))
        assertThat(result.upload.removed)
            .containsExactly(RemovedRecord(SyncKind.MOVIE_FAVORITE, "1", 5_000))
        assertThat(result.changes.isEmpty).isTrue()
    }

    @Test
    fun `a removal from another device takes the row out here, and keeps that device's time`() {
        val local = data(films = listOf(film("1", 100)))
        val laptopFile = data(
            deviceId = laptop,
            removed = listOf(RemovedRecord(SyncKind.MOVIE_FAVORITE, "1", 400)),
        )
        val result = sync(local, previous = local, remotes = listOf(laptopFile), now = 9_000)
        assertThat(result.changes.removed)
            .containsExactly(RemovedRecord(SyncKind.MOVIE_FAVORITE, "1", 400))
        assertThat(result.upload.movieFavorites).isEmpty()
        assertThat(result.upload.removed)
            .containsExactly(RemovedRecord(SyncKind.MOVIE_FAVORITE, "1", 400))
    }

    @Test
    fun `marking something again after it was removed elsewhere keeps it, and forgets the removal`() {
        val local = data(films = listOf(film("1", 900)))
        val laptopFile = data(deviceId = laptop, removed = listOf(RemovedRecord(SyncKind.MOVIE_FAVORITE, "1", 400)))
        val result = sync(local, previous = local, remotes = listOf(laptopFile))
        assertThat(result.changes.isEmpty).isTrue()
        assertThat(result.upload.movieFavorites).containsExactly(film("1", 900))
        assertThat(result.upload.removed).isEmpty()
    }

    @Test
    fun `the newest position wins in either direction, and a tie keeps this device's`() {
        val here = position("5", ms = 60_000, at = 300)
        val newer = position("5", ms = 90_000, at = 400)
        val older = position("5", ms = 30_000, at = 200)
        assertThat(sync(data(progress = listOf(here)), remotes = listOf(data(progress = listOf(newer), deviceId = laptop))).changes.progress)
            .containsExactly(newer)
        assertThat(sync(data(progress = listOf(here)), remotes = listOf(data(progress = listOf(older), deviceId = laptop))).changes.isEmpty)
            .isTrue()
        val sameAge = position("5", ms = 1, at = 300)
        val tie = sync(data(progress = listOf(here)), remotes = listOf(data(progress = listOf(sameAge), deviceId = laptop)))
        assertThat(tie.changes.isEmpty).isTrue()
        assertThat(tie.upload.watchProgress).containsExactly(here)
    }

    @Test
    fun `a wiped device removes nothing anywhere, and is filled back up`() {
        val previous = data(films = listOf(film("1", 100)), progress = listOf(position("5", 1, 100)), deviceId = phone)
        val laptopFile = data(films = listOf(film("1", 100)), progress = listOf(position("5", 1, 100)), deviceId = laptop)
        val result = sync(data(), previous = previous, remotes = listOf(laptopFile))
        assertThat(result.upload.removed).isEmpty()
        assertThat(result.changes.movieFavorites).containsExactly(film("1", 100))
        assertThat(result.changes.progress).hasSize(1)
    }

    @Test
    fun `removals older than a year are forgotten`() {
        val now = SyncReconciler.REMOVAL_RETENTION_MILLIS + 50_000
        val ancient = RemovedRecord(SyncKind.WATCHLIST, "3", 10_000, contentType = "movie")
        val recent = RemovedRecord(SyncKind.WATCHLIST, "4", now - 1_000, contentType = "movie")
        val result = sync(data(), previous = data(deviceId = phone, removed = listOf(ancient, recent)), now = now)
        assertThat(result.upload.removed).containsExactly(recent)
    }

    @Test
    fun `three devices agree even when one learns of a removal before it learns of a re-add`() {
        // The laptop removes film 1 at 400. The phone re-adds it at 600 while the desktop is off.
        // The desktop then syncs with the laptop's file only, adopting the removal - at 400, not now.
        val laptopFile = data(deviceId = laptop, removed = listOf(RemovedRecord(SyncKind.MOVIE_FAVORITE, "1", 400)))
        val deskLocal = data(films = listOf(film("1", 100)))
        val deskFirst = sync(deskLocal, previous = deskLocal.copy(deviceId = desk), remotes = listOf(laptopFile), device = desk, now = 700)
        assertThat(deskFirst.changes.removed.single().atEpochMillis).isEqualTo(400)

        // Later the phone's file appears. Its mark at 600 beats the removal at 400 on every device.
        val phoneFile = data(deviceId = phone, films = listOf(film("1", 600)))
        val deskAfter = data()
        val deskSecond = sync(deskAfter, previous = deskFirst.upload, remotes = listOf(laptopFile, phoneFile), device = desk, now = 800)
        assertThat(deskSecond.changes.movieFavorites).containsExactly(film("1", 600))
        val laptopSecond = sync(data(), previous = laptopFile, remotes = listOf(deskSecond.upload, phoneFile), device = laptop, now = 900)
        assertThat(laptopSecond.upload.movieFavorites).containsExactly(film("1", 600))
    }

    @Test
    fun `reconciling twice with the same files changes nothing the second time`() {
        val laptopFile = data(
            deviceId = laptop,
            films = listOf(film("9", 300)),
            progress = listOf(position("5", 100, 300)),
            removed = listOf(RemovedRecord(SyncKind.SERIES_FAVORITE, "2", 250)),
        )
        val local = data(series = listOf(film("2", 100)), recent = listOf(film("c1", 50)))
        val first = sync(local, previous = local, remotes = listOf(laptopFile), now = 1_000)
        val applied = local.applying(first.changes)
        val second = sync(applied, previous = first.upload, remotes = listOf(laptopFile), now = 2_000)
        assertThat(second.changes.isEmpty).isTrue()
        assertThat(second.uploadNeeded(first.upload)).isFalse()
    }

    @Test
    fun `the same id saved as a film and as a series are two different rows`() {
        val local = data(saved = listOf(WatchlistRecord("movie", "1", 100)))
        val laptopFile = data(deviceId = laptop, removed = listOf(RemovedRecord(SyncKind.WATCHLIST, "1", 500, contentType = "series")))
        val result = sync(local, previous = local, remotes = listOf(laptopFile))
        assertThat(result.changes.isEmpty).isTrue()
        assertThat(result.upload.watchlist).containsExactly(WatchlistRecord("movie", "1", 100))
    }

    @Test
    fun `which series an episode belongs to survives a newer position from a device that did not know`() {
        val local = data(progress = listOf(position("e1", 10, 100, type = "episode", series = "s9")))
        val laptopFile = data(deviceId = laptop, progress = listOf(position("e1", 50, 200, type = "episode")))
        val result = sync(local, remotes = listOf(laptopFile))
        assertThat(result.upload.watchProgress.single().seriesId).isEqualTo("s9")
        assertThat(result.upload.watchProgress.single().positionMs).isEqualTo(50)
    }

    @Test
    fun `a row differing only in its series is not a change, so the phone does not rewrite it forever`() {
        val local = data(progress = listOf(position("e1", 10, 100, type = "episode")))
        val laptopFile = data(deviceId = laptop, progress = listOf(position("e1", 10, 100, type = "episode", series = "s9")))
        assertThat(sync(local, remotes = listOf(laptopFile)).changes.isEmpty).isTrue()
    }

    @Test
    fun `applying never overwrites something newer than the plan`() {
        val plan = SyncChanges(
            movieFavorites = listOf(film("1", 300)),
            removed = listOf(RemovedRecord(SyncKind.SERIES_FAVORITE, "2", 300)),
        )
        // Both rows were touched after the plan was made: favourite 1 re-marked at 500, series 2 at 400.
        val now = data(films = listOf(film("1", 500)), series = listOf(film("2", 400)))
        val applied = now.applying(plan)
        assertThat(applied.movieFavorites).containsExactly(film("1", 500))
        assertThat(applied.seriesFavorites).containsExactly(film("2", 400))
    }

    @Test
    fun `applying writes and removes what is older`() {
        val plan = SyncChanges(
            progress = listOf(position("5", 900, 600)),
            removed = listOf(RemovedRecord(SyncKind.RECENT_CHANNEL, "c1", 300)),
        )
        val applied = data(progress = listOf(position("5", 100, 200)), recent = listOf(film("c1", 100))).applying(plan)
        assertThat(applied.watchProgress).containsExactly(position("5", 900, 600))
        assertThat(applied.recentChannels).isEmpty()
    }
}
