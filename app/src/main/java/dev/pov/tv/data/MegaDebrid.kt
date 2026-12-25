package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R
import org.json.JSONObject
import java.io.IOException

/**
 * Mega-Debrid, for file-hoster links only. Its API takes the account's login and password (there is no API key)
 * and gives a token that lasts until the next sign-in, so one token is shared and renewed one request at a time.
 */
internal object MegaDebrid {
    private const val LOGIN = "megadebrid.login"
    private const val PASSWORD = "megadebrid.password"
    private const val API = "https://www.mega-debrid.eu/api.php"
    private var token: Pair<String, String>? = null

    fun login(store: SecureStore): String = store.get(LOGIN)
    fun connected(store: SecureStore) = store.get(LOGIN).isNotBlank() && store.get(PASSWORD).isNotBlank()

    /** Signs in once and keeps the account only when it works. */
    fun connect(store: SecureStore, login: String, password: String) {
        require(login.isNotBlank() && password.isNotBlank()) { L10n.tr(R.string.tc_enter_your_megadebrid_login_and_password, "Enter your Mega-Debrid login and password.") }
        val answer = signIn(login.trim(), password)
        store.putAll(mapOf(LOGIN to login.trim(), PASSWORD to password))
        synchronized(this) { token = account(store) to answer }
    }

    fun disconnect(store: SecureStore) { store.putAll(mapOf(LOGIN to "", PASSWORD to "")); synchronized(this) { token = null } }

    private fun account(store: SecureStore) = store.get(LOGIN) + "\u0000" + store.get(PASSWORD)

    /** The direct address and, when given, the name behind a hoster link. */
    fun unlock(store: SecureStore, link: String): Pair<String, String> {
        val first = current(store, null)
        var answer = ask("getLink&token=${Net.encode(first)}", listOf("link" to link))
        if (!ok(answer) && "token" in "${answer.optString("response_code")} ${answer.optString("response_text")}".lowercase())
            answer = ask("getLink&token=${Net.encode(current(store, first))}", listOf("link" to link))
        if (!ok(answer)) throw IOException(problem(answer))
        // Some answers wrap the address in quotes.
        return answer.optString("debridLink").trim().trim('"') to answer.optString("filename")
    }

    /** The shared token; [stale] is one the service just refused. */
    private fun current(store: SecureStore, stale: String?): String = synchronized(this) {
        val account = account(store)
        token?.takeIf { it.first == account && it.second != stale }?.second
            ?: signIn(store.get(LOGIN), store.get(PASSWORD)).also { token = account to it }
    }

    private fun signIn(login: String, password: String): String {
        val answer = ask("connectUser&login=${Net.encode(login)}&password=${Net.encode(password)}", null)
        if (!ok(answer)) throw IOException(problem(answer))
        return answer.optString("token").ifBlank { throw IOException("gave no sign-in token.") }
    }

    private fun ok(answer: JSONObject) = answer.optString("response_code") == "ok"
    private fun problem(answer: JSONObject) = answer.optString("response_text").ifBlank { answer.optString("response_code") }.ifBlank { L10n.tr(R.string.tc_could_not_unlock_this_link, "could not unlock this link.") }.take(160)

    /** The address holds the password or token, so an error never repeats it. */
    private fun ask(action: String, form: List<Pair<String, String>>?): JSONObject {
        val text = try { if (form == null) Net.raw("$API?action=$action") else Net.form("$API?action=$action", "POST", emptyMap(), form) }
            catch (error: ApiException) { throw IOException(if (error.code > 0) "answered with error ${error.code}." else "could not be reached.") }
        return try { JSONObject(text) } catch (_: Exception) { throw IOException("gave an unreadable answer.") }
    }
}
