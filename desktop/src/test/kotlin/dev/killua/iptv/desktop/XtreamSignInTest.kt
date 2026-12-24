package dev.killua.iptv.desktop

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Test

/**
 * What a provider's answer to a sign-in is taken to mean, over a real socket.
 *
 * The distinction that matters is between *no* and *not an answer*: the first throws a kept sign-in
 * away, and the second must not.
 */
class XtreamSignInTest {
    private val server = MockWebServer().apply { start() }
    private val address get() = "http://127.0.0.1:${server.port}/"

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `an account over HTTP is let in and reported as cleartext`() {
        val result = answered("""{"user_info":{"auth":1,"username":"viewer","status":"Active"}}""")

        assertThat((result as SignInResult.Ok).isCleartext).isTrue()
    }

    @Test
    fun `a wrong password and a lapsed or disabled account are the provider saying no`() {
        listOf(
            """{"user_info":{"auth":0}}""",
            """{"user_info":{"auth":1,"status":"Expired"}}""",
            """{"user_info":{"auth":1,"status":"Banned"}}""",
        ).forEach { body ->
            assertThat(answered(body)).isEqualTo(SignInResult.Rejected(saidNo = true))
        }
    }

    @Test
    fun `a page that is not an account says nothing about the account`() {
        listOf("<html><body>Be right back</body></html>", "", "[]").forEach { body ->
            assertThat(answered(body)).isEqualTo(SignInResult.Rejected(saidNo = false))
        }
    }

    @Test
    fun `a server in trouble is unreachable rather than a refusal`() {
        server.enqueue(MockResponse(code = 503))

        assertThat(signIn()).isInstanceOf(SignInResult.Unreachable::class.java)
    }

    private fun answered(body: String): SignInResult {
        server.enqueue(MockResponse(body = body))
        return signIn()
    }

    private fun signIn() = runBlocking {
        XtreamDesktopClient().signIn(address, "viewer", "not-a-real-password")
    }
}
