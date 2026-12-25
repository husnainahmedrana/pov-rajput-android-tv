package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The answers are the ones in TorBox's own API description (2026-12-25). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TorBoxNewsServerTest {
    private val calls = mutableListOf<String>()

    private fun api(answer: String) = TorBoxApi(object : TorBoxCredentials {
        override fun get(key: String) = "token"
        override fun put(key: String, value: String) = Unit
    }, { address, method, headers, _ ->
        calls += "$method ${address.substringAfter("/v1/api")}"
        assertEquals("Bearer token", headers["Authorization"])
        JSONObject(answer)
    })

    private fun login(password: String, error: String = "null") =
        """{"success":true,"error":$error,"detail":"","data":{"host":"nntp.torbox.app","port":563,"ssl":true,"connections":10,"username":"me","password":$password}}"""

    @Test fun firstRequestGivesTheLogin() {
        val made = api(login("\"secret\"")).newsServerLogin()
        assertEquals("me" to "secret", made.user to made.password)
        assertEquals(listOf("GET /usenet/provider/account"), calls)
    }

    @Test fun hiddenPasswordIsNotTakenForOneAndNothingIsReset() {
        assertEquals("", api(login("\"********\"", "\"DUPLICATE_ITEM\"")).newsServerLogin().password)
        assertEquals("", api(login("null")).newsServerLogin().password)
        assertTrue(calls.none { it.startsWith("POST") })
    }

    @Test fun newPasswordOnlyWhenAsked() {
        assertEquals("fresh", api(login("\"fresh\"")).newsServerLogin(newPassword = true).password)
        assertEquals(listOf("POST /usenet/provider/account/resetpw"), calls)
    }

    @Test fun otherPlansAreToldAboutPro() {
        val error = assertThrows(ApiException::class.java) { api("""{"success":false,"error":"PLAN_RESTRICTED_FEATURE","detail":"","data":null}""").newsServerLogin() }
        assertTrue(error.message!!.contains("Pro plan"))
    }

    @Test fun addsOnceAndKeepsTheViewersOwnSettings() {
        val other = NewsProviders.create("Mine", "news.example.com", 563, true, "a", "b", 20, false)
        val added = NewsProviders.withTorBox(listOf(other), "me", "one")
        assertEquals(listOf("Mine", "TorBox"), added.map { it.name })
        assertEquals(10, added[1].connections)
        val again = NewsProviders.withTorBox(added.map { if (it.name == "TorBox") it.copy(connections = 4, backup = true) else it }, "me", "two")
        assertEquals(2, again.size)
        assertEquals(added[1].copy(password = "two", connections = 4, backup = true), again[1])
        assertEquals(other, again[0])
    }

    @Test fun theBetaTakesTheAccountsEmailAndKeyAndLeavesTheStandardServerAlone() {
        val login = api("""{"success":true,"data":{"email":"me@example.com","plan":2}}""").betaNewsLogin()
        assertEquals("me@example.com" to "token", login.user to login.password)
        val made = NewsProviders.withTorBoxBeta(NewsProviders.withTorBox(emptyList(), "me", "one"), login.user, login.password)
        assertEquals(listOf(true, true), made.map { it.enabled })
        assertEquals("news-beta.torbox.app", made[1].host)
        assertEquals(2, NewsProviders.withTorBoxBeta(made, login.user, login.password).size)
    }

    @Test fun aNewKeyReachesTheBetaAndNothingElse() {
        val made = NewsProviders.withTorBoxBeta(NewsProviders.withTorBox(emptyList(), "me", "old"), "me@example.com", "old")
        assertEquals(listOf("old", "new"), NewsProviders.withNewTorBoxKey(made, "old", "new")!!.map { it.password })
        assertEquals(null, NewsProviders.withNewTorBoxKey(made, "another", "new"))
    }
}
