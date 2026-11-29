package dev.killua.iptv.data.repository

import dev.killua.iptv.domain.model.SessionState
import dev.killua.iptv.domain.repository.PlaylistSourceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Puts the playlist someone is already signed in to into the list of playlists.
 *
 * Without this, the first thing an existing viewer sees on the new screen is an empty list while
 * their library is plainly full of channels - and their own playlist would be a stranger to the
 * screen that manages playlists.
 *
 * Deliberately not done by the 10-to-11 migration, which is where it first looks like it belongs.
 * A migration that invented a row would be writing a value no version had ever validated, and it
 * would have to guess at a name. Here the account is in front of us, with the address the sign-in
 * canonicalised and whatever the viewer called it.
 *
 * Only ever adds. It never removes a source because an account went away, because those are
 * different lifetimes: signing out of an Xtream account is not a statement about the playlists
 * someone keeps.
 */
class PlaylistAdoption(
    scope: CoroutineScope,
    session: Flow<SessionState>,
    private val sources: PlaylistSourceRepository,
) {
    /**
     * The last address taken, so a session that re-emits does not re-read the table each time.
     *
     * Session state changes on every validation and every warning, which is several times a
     * launch. Adoption is already idempotent - this only keeps it from being idempotent *and*
     * repeated.
     */
    private var lastAdopted: String? = null

    init {
        scope.launch {
            session.collect { state ->
                val account = (state as? SessionState.Authenticated)?.account ?: return@collect
                if (!account.isPlaylist) return@collect
                if (account.serverUrl == lastAdopted) return@collect
                try {
                    sources.adopt(account.serverUrl, account.displayName.orEmpty())
                    lastAdopted = account.serverUrl
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Throwable) {
                    // A launch is not the moment to fail over a list nobody has asked to see yet.
                    // Left unrecorded so the next emission tries again.
                }
            }
        }
    }
}
