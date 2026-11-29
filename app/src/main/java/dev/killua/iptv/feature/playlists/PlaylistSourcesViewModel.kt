package dev.killua.iptv.feature.playlists

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.killua.iptv.core.network.StreamUrlRefusal
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources
import dev.killua.iptv.domain.repository.AddSourceOutcome
import dev.killua.iptv.domain.repository.PlaylistSourceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PlaylistSourcesUiState(
    val sources: List<PlaylistSource> = emptyList(),
    /** True once the list is at [PlaylistSources.MAX_SOURCES], so the screen can say so early. */
    val isFull: Boolean = false,
    /** An add in flight. The address is being opened, which can take a moment on a large list. */
    val isAdding: Boolean = false,
    val message: String? = null,
    val errorMessage: String? = null,
)

/**
 * The playlists, as a screen sees them.
 *
 * Holds no list of its own: the repository's flow is the single copy, and everything this does is
 * ask it to change. The only state here is what is in flight and what the last action said.
 */
class PlaylistSourcesViewModel(
    private val repository: PlaylistSourceRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(PlaylistSourcesUiState())
    val state: StateFlow<PlaylistSourcesUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.sources.collect { sources ->
                mutableState.update {
                    it.copy(sources = sources.all, isFull = sources.isFull)
                }
            }
        }
    }

    fun add(url: String, name: String) {
        if (mutableState.value.isAdding) return
        mutableState.update { it.copy(isAdding = true, message = null, errorMessage = null) }
        viewModelScope.launch {
            val outcome = try {
                repository.add(url, name)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                // A failure opening an address is the address's problem as far as the viewer is
                // concerned, and the exception itself may carry the address. Neither goes to
                // the screen.
                AddSourceOutcome.Unreachable
            }
            mutableState.update { current ->
                // Same sentence either way; only where it is shown differs.
                when (outcome) {
                    is AddSourceOutcome.Added ->
                        current.copy(isAdding = false, message = outcome.explain())
                    else -> current.copy(isAdding = false, errorMessage = outcome.explain())
                }
            }
        }
    }

    fun remove(id: String) = mutate { repository.remove(id) }

    fun rename(id: String, name: String) = mutate { repository.rename(id, name) }

    fun setEnabled(id: String, isEnabled: Boolean) = mutate {
        repository.setEnabled(id, isEnabled)
    }

    fun dismissMessage() = mutableState.update { it.copy(message = null, errorMessage = null) }

    /**
     * The three changes that cannot fail in a way the viewer can act on.
     *
     * They touch a list of at most ten rows that is already on screen, so there is nothing to
     * report on success and nothing to retry on failure - the flow simply does not change, and
     * the row stays as it was.
     */
    private fun mutate(change: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                change()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                mutableState.update { it.copy(errorMessage = "That did not work. Try again.") }
            }
        }
    }
}

/**
 * What to tell the viewer, for everything that is not success.
 *
 * Kept as a pure function rather than written into the screen so it can be tested, and so the two
 * clients cannot word the same refusal differently. None of these ever contains the address: a
 * playlist address can carry a provider's credentials, and a message is the one thing on this
 * screen that gets read aloud, screenshotted and pasted into a bug report.
 */
internal fun AddSourceOutcome.explain(): String = when (this) {
    is AddSourceOutcome.Added -> "Added ${source.label}."

    is AddSourceOutcome.AlreadyPresent ->
        "You already have that playlist, as \"${existing.label}\"."

    AddSourceOutcome.Full ->
        "That is ${PlaylistSources.MAX_SOURCES} playlists, which is as many as this holds. " +
            "Remove one first."

    // The failure this whole screen will be asked about. Naming the thing someone actually
    // pasted saves the round of questions that otherwise follows.
    AddSourceOutcome.NotAPlaylist ->
        "That address answered, but what came back is not a playlist. A Kodi repository looks " +
            "like this: it holds add-ons, not channels. An .m3u address is what belongs here."

    AddSourceOutcome.Unreachable ->
        "Nothing answered at that address. Check it, and check this device is online."

    is AddSourceOutcome.Refused -> reason.explain()
}

private fun StreamUrlRefusal.explain(): String = when (this) {
    // The one that is a real defence rather than a typo, so it says what it prevented.
    StreamUrlRefusal.LoopbackAddress, StreamUrlRefusal.PrivateAddress ->
        "That address points inside your own network. A playlist is not allowed to send this " +
            "app to your router or to another device in your home."

    StreamUrlRefusal.UnsupportedScheme ->
        "Only http and https addresses can be opened. A file on this device is not one, and " +
            "neither is rtsp or udp."

    StreamUrlRefusal.UserInfoNotAllowed ->
        "That address carries a user name and password in it. Sign in with Server details " +
            "instead, so they are not part of an address."

    StreamUrlRefusal.Empty -> "Enter the address of an .m3u playlist."

    StreamUrlRefusal.TooLong -> "That address is far too long to be a playlist address."

    StreamUrlRefusal.ControlCharacter ->
        "That address has characters in it that cannot be part of one. Paste it again."

    StreamUrlRefusal.Malformed, StreamUrlRefusal.MissingHost ->
        "That is not a web address. It should start with https:// and name a host."
}
