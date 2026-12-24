package dev.killua.iptv.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.domain.model.AccountStatus
import dev.killua.iptv.domain.model.RemoteAccount
import dev.killua.iptv.domain.model.XtreamCredentials
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The sign-in screen, actually running, with the provider replaced by one that answers at once.
 *
 * *Stay signed in* kept the account and never used it: the form filled itself in and waited for
 * somebody to press the button. Every class behind the form was tested and correct, so the only test
 * that could have caught it is one that opens the form and touches nothing.
 *
 * What a provider's answer *means* is [XtreamSignInTest], over a real socket. It is not done here
 * because this harness lets a coroutine carry on wherever its network call ended, on a thread that
 * then deadlocks against the one drawing; the program itself always comes back to the drawing one.
 */
@OptIn(ExperimentalTestApi::class)
class SignInScreenTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    /** What the provider says next, or null for yes. */
    private var refusal: SignInResult? = null
    private var asked = 0

    private val client = object : SignInClient {
        override suspend fun signIn(server: String, username: String, password: String) =
            answer(server, username, password)

        override suspend fun signInWithLink(link: String) =
            answer(link.substringBefore("get.php"), "viewer", "not-a-real-password")

        private fun answer(server: String, username: String, password: String): SignInResult {
            asked++
            return refusal ?: SignInResult.Ok(
                credentials = XtreamCredentials("desktop", server, username, password),
                account = RemoteAccount(
                    username = username,
                    status = AccountStatus.Active,
                    expiresAtEpochSeconds = null,
                    activeConnections = null,
                    maximumConnections = null,
                    serverTimezone = null,
                    allowedOutputFormats = emptySet(),
                ),
                isCleartext = server.startsWith("http://"),
            )
        }
    }

    private val address = "http://provider.example:8080/"
    private val vault by lazy { CredentialVault(folder.root, ReversingCipher) }
    private val stored = StoredSignIn(address, "viewer", "not-a-real-password")

    private var launch by mutableStateOf(0)
    private var preferences by mutableStateOf(DesktopPreferences())
    private var preferencesLoaded by mutableStateOf(true)
    private var session: DesktopSession? = null

    @Test
    fun `a kept account signs itself in without a single press`() {
        vault.save(stored.copy(cleartextAccepted = true))

        open()

        waitForSession()
        assertThat(session?.credentials?.username).isEqualTo("viewer")
        assertThat(vault.load()?.cleartextAccepted).isTrue()
    }

    @Test
    fun `an HTTPS account signs itself in and never meets the warning`() {
        vault.save(stored.copy(server = "https://provider.example/"))

        open()

        waitForSession()
        assertThat(vault.load()?.cleartextAccepted).isFalse()
    }

    @Test
    fun `signed out it asks nobody anything`() {
        open()
        compose.waitForIdle()

        assertThat(asked).isEqualTo(0)
        assertThat(session).isNull()
    }

    @Test
    fun `a kept playlist link signs itself in as well`() {
        val link = "${address}get.php?username=viewer&password=not-a-real-password"
        vault.save(StoredSignIn(link = link, cleartextAccepted = true))

        open()

        waitForSession()
    }

    @Test
    fun `the HTTP warning is asked once and not at the next launch`() {
        // Exactly what an account kept by an earlier version looks like: no answer on file.
        vault.save(stored)
        open()
        waitForText(WARNING)
        assertThat(session).isNull()

        compose.onNodeWithText(CONTINUE).performClick()
        waitForSession()

        relaunch()
        waitForSession()
        compose.onNodeWithText(WARNING).assertDoesNotExist()
    }

    @Test
    fun `an answer about one account does not cover another`() {
        openFilledIn(stored.copy(cleartextAccepted = true))

        compose.onNodeWithText("Username").performTextInput("someone-else-")
        compose.onNodeWithText("Sign in").performScrollTo().performClick()

        waitForText(WARNING)
        assertThat(session).isNull()
    }

    @Test
    fun `going back from the warning keeps nothing`() {
        openFilledIn()
        // The form is full and the box is ticked, and this computer holds nothing: what a first
        // sign-in looks like, without typing it.
        vault.forget()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        waitForText(WARNING)

        compose.onNodeWithText("Back").performScrollTo().performClick()
        compose.waitForIdle()

        assertThat(vault.hasStored).isFalse()
        assertThat(session).isNull()
    }

    @Test
    fun `without the box nothing is kept and the warning is asked again`() {
        openFilledIn(stored.copy(cleartextAccepted = true))
        compose.onNodeWithText("Stay signed in on this computer").performScrollTo().performClick()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        waitForText(WARNING)
        assertThat(vault.hasStored).isFalse()

        compose.onNodeWithText(CONTINUE).performScrollTo().performClick()

        waitForSession()
        assertThat(vault.hasStored).isFalse()
    }

    @Test
    fun `it waits for the stored preferences so the account keeps its name`() {
        vault.save(stored.copy(cleartextAccepted = true))
        preferencesLoaded = false
        open()
        compose.waitForIdle()
        assertThat(asked).isEqualTo(0)

        val fingerprint = DesktopUserData.fingerprintOf(address, "viewer")
        preferences = DesktopPreferences(playlistNames = mapOf(fingerprint to "Living room"))
        preferencesLoaded = true

        waitForSession()
        assertThat(session?.account?.label).isEqualTo("Living room")
    }

    @Test
    fun `an answer that is not about the account does not cost the kept sign-in`() {
        vault.save(stored.copy(cleartextAccepted = true))
        refusal = SignInResult.Rejected(saidNo = false)

        open()

        waitForText(REJECTED)
        assertThat(vault.hasStored).isTrue()
    }

    @Test
    fun `a provider that says no does`() {
        vault.save(stored.copy(cleartextAccepted = true))
        refusal = SignInResult.Rejected(saidNo = true)

        open()

        waitForText(REJECTED)
        assertThat(vault.hasStored).isFalse()
    }

    @Test
    fun `in a short window the button is reached with the mouse wheel`() {
        open(DpSize(420.dp, 320.dp))
        compose.onNodeWithText("Sign in").assertIsNotDisplayed()

        var notches = 0
        while (!isOnScreen("Sign in") && notches++ < 20) {
            compose.onNodeWithTag(WINDOW).performMouseInput {
                moveTo(center)
                scroll(5f)
            }
            compose.waitForIdle()
        }
        compose.onNodeWithText("Sign in").assertIsDisplayed()

        compose.onNodeWithText("developed by MyNameIsKillua", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        // And back up again, which is the half that a centred form without scrolling also lost.
        compose.onNodeWithText("Killua IPTV").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `in a short window the warning scrolls itself into sight`() {
        vault.save(stored)

        open(DpSize(420.dp, 320.dp))

        waitForText(WARNING)
        compose.onNodeWithText(CONTINUE).assertIsDisplayed()
    }

    private fun isOnScreen(text: String) =
        runCatching { compose.onNodeWithText(text).assertIsDisplayed() }.isSuccess

    /** The form as someone left it who could not get in just now, with the network back again. */
    private fun openFilledIn(kept: StoredSignIn = stored) {
        vault.save(kept)
        refusal = SignInResult.Unreachable("")
        open()
        waitForText("The server could not be reached.")
        refusal = null
    }

    /** Small on purpose: every frame of these is drawn in software, and size is what that costs. */
    private fun open(size: DpSize = DpSize(480.dp, 600.dp)) {
        compose.setContent {
            KilluaDesktopTheme {
                Box(Modifier.size(size).testTag(WINDOW)) {
                    // A new key is a new launch: everything the screen remembered is gone.
                    key(launch) {
                        SignInScreen(
                            client = client,
                            preferences = preferences,
                            preferencesLoaded = preferencesLoaded,
                            onPreferencesChange = { preferences = it },
                            vault = vault,
                        ) { session = it }
                    }
                }
            }
        }
    }

    private fun relaunch() {
        session = null
        launch++
    }

    // Settled rather than waited for. The provider here answers at once, so a screen that has
    // nothing left to do and has not got there is never going to - and says so in a second.
    private fun waitForSession() {
        compose.waitForIdle()
        assertThat(session).isNotNull()
    }

    private fun waitForText(text: String) {
        compose.waitForIdle()
        compose.onNodeWithText(text).assertExists()
    }

    /** Not the plain text, which is all these tests need; the real cipher has its own. */
    private object ReversingCipher : SecretCipher {
        override val isAvailable = true
        override fun protect(plain: ByteArray) = plain.reversedArray()
        override fun unprotect(sealed: ByteArray) = sealed.reversedArray()
    }

    private companion object {
        const val WINDOW = "window"
        const val WARNING = "This account uses HTTP"
        const val CONTINUE = "Continue anyway"
        const val REJECTED = "The provider did not accept those details."
    }
}
