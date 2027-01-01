package com.ehviewer.core.network

import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.CookiesStorage
import io.ktor.http.Cookie
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object EhCookieStore : WebViewCookieStorage(getCookieManager())

enum class IdentityCookies {
    Missing,
    Incomplete,
    Present,
}

private const val KEY_IPB_MEMBER_ID = "ipb_member_id"
private const val KEY_IPB_PASS_HASH = "ipb_pass_hash"
private const val KEY_IGNEOUS = "igneous"
private const val KEY_UTMP_NAME = "__utmp"
private val authenticationCookies = setOf(KEY_IPB_MEMBER_ID, KEY_IPB_PASS_HASH, KEY_IGNEOUS)

class CookieCredentials private constructor(val memberId: String, val passHash: String) {
    companion object {
        private val validId = Regex("[1-9][0-9]{0,19}")
        private val validHash = Regex("[A-Za-z0-9._~-]{1,256}")

        fun create(memberId: String, passHash: String): CookieCredentials? {
            val id = memberId.trim()
            val hash = passHash.trim()
            if (!validId.matches(id) || !validHash.matches(hash)) return null
            return CookieCredentials(id, hash)
        }

        fun parse(text: String): CookieCredentials? {
            if (text.length > 16384) return null
            val values = mutableMapOf<String, String>()
            val header = text.trim().replaceFirst(Regex("(?i)^cookie\\s*:"), "")
            for (entry in header.split(';', '\n', '\r')) {
                val separator = entry.indexOfAny(charArrayOf('=', ':'))
                if (separator < 0) continue
                val name = entry.substring(0, separator).trim().lowercase()
                if (name != KEY_IPB_MEMBER_ID && name != KEY_IPB_PASS_HASH) continue
                val value = entry.substring(separator + 1).trim()
                if (values.put(name, value)?.let { it != value } == true) return null
            }
            return create(values[KEY_IPB_MEMBER_ID] ?: return null, values[KEY_IPB_PASS_HASH] ?: return null)
        }
    }
}

open class WebViewCookieStorage internal constructor(private val manager: CookieManager) : CookiesStorage {
    private val mutations = Mutex()
    private val urlE = URLBuilder(URLProtocol.HTTPS, "e-hentai.org").build()
    private val urlEx = URLBuilder(URLProtocol.HTTPS, "exhentai.org").build()
    private val forums = URLBuilder(URLProtocol.HTTPS, "forums.e-hentai.org").build()
    private val tipsCookie = Cookie(name = "nw", value = "1")

    suspend fun removeAllCookies() = mutate {
        manager.removeAllCookies()
        check(identityCookies() == IdentityCookies.Missing) { "WebView did not clear the saved session" }
        manager.flush()
    }

    fun identityCookies(): IdentityCookies {
        val eCookies = manager.getCookies(urlE).orEmpty()
        if (!eCookies[KEY_IPB_MEMBER_ID].isNullOrBlank() && !eCookies[KEY_IPB_PASS_HASH].isNullOrBlank()) {
            return IdentityCookies.Present
        }
        val hasPartialIdentity = sequenceOf(eCookies, manager.getCookies(urlEx).orEmpty(), manager.getCookies(forums).orEmpty())
            .any { cookies -> authenticationCookies.any { !cookies[it].isNullOrBlank() } }
        return if (hasPartialIdentity) IdentityCookies.Incomplete else IdentityCookies.Missing
    }

    suspend fun clearIgneous() = mutate {
        manager.setCookie(urlEx, Cookie(KEY_IGNEOUS, "", maxAge = 0, domain = urlEx.host, path = "/"))
        manager.flush()
    }

    suspend fun installLoginCookies(staged: LoginCookies) = mutate {
        check(identityCookies() == IdentityCookies.Missing) { "An existing session must be kept or explicitly signed out" }
        val writes = staged.writes.filter { (url, cookie) ->
            url.protocol == URLProtocol.HTTPS &&
                (url.host == urlE.host || url.host == forums.host) && cookie.name != KEY_UTMP_NAME
        }
        installIdentity(writes)
    }

    suspend fun importIdentity(credentials: CookieCredentials, verify: suspend (LoginCookies) -> Unit) {
        fun identity(url: Url, name: String, value: String) = url to Cookie(
            name = name,
            value = value,
            domain = url.host,
            path = "/",
            maxAge = 31_536_000,
            secure = true,
            httpOnly = true,
        )

        val writes = listOf(urlE, urlEx).flatMap { url ->
            listOf(
                identity(url, KEY_IPB_MEMBER_ID, credentials.memberId),
                identity(url, KEY_IPB_PASS_HASH, credentials.passHash),
            )
        }
        // Verify in an isolated jar. Never publish response cookies or hold the WebView lock during I/O.
        val staged = LoginCookies()
        try {
            for ((url, cookie) in writes) staged.addCookie(url, cookie)
            verify(staged)
        } finally {
            staged.close()
        }
        mutate {
            check(identityCookies() == IdentityCookies.Missing) { "Sign out before importing another session" }
            installIdentity(writes)
        }
    }

    private suspend fun installIdentity(writes: List<Pair<Url, Cookie>>) {
        val installedIdentity = mutableListOf<Pair<Url, Cookie>>()
        try {
            for ((url, cookie) in writes) {
                if (cookie.name in authenticationCookies) installedIdentity.add(url to cookie)
                manager.setCookie(url, cookie)
            }
            check(identityCookies() == IdentityCookies.Present) { "The login did not establish a session" }
            manager.flush()
        } catch (failure: Exception) {
            for ((url, cookie) in installedIdentity.asReversed()) {
                runCatching { manager.setCookie(url, cookie.copy(value = "", maxAge = 0, expires = null)) }
                    .onFailure { failure.addSuppressed(it) }
            }
            runCatching { manager.flush() }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    private suspend fun <T> mutate(block: suspend () -> T): T = mutations.withLock {
        // Once submitted, WebView cannot cancel a mutation. Keep the lock until its callback.
        withContext(NonCancellable) { block() }
    }

    fun getUserId() = manager.getCookies(urlE)?.get(KEY_IPB_MEMBER_ID)

    fun getHathPerks() = manager.getCookies(urlE)?.get("hath_perks")?.substringBefore('-')

    fun getIdentityCookies(): List<Pair<String, String?>> {
        val eCookies = manager.getCookies(urlE)
        val exCookies = manager.getCookies(urlEx)
        return listOf(
            KEY_IPB_MEMBER_ID to eCookies?.get(KEY_IPB_MEMBER_ID),
            KEY_IPB_PASS_HASH to eCookies?.get(KEY_IPB_PASS_HASH),
            KEY_IGNEOUS to exCookies?.get(KEY_IGNEOUS),
        )
    }

    fun isCloudflareBypassed() = manager.getCookies(urlE)?.containsKey("cf_clearance") == true

    fun flush() = manager.flush()

    // See https://github.com/Ehviewer-Overhauled/Ehviewer/issues/873
    override suspend fun addCookie(requestUrl: Url, cookie: Cookie) {
        if (cookie.name != KEY_UTMP_NAME) {
            mutate { manager.setCookie(requestUrl, cookie) }
        }
    }

    override fun close() = Unit

    override suspend fun get(requestUrl: Url): List<Cookie> {
        val cookies = manager.getCookies(requestUrl).orEmpty().map { Cookie(it.key, it.value) }
        return if (requestUrl.host == urlE.host) cookies + tipsCookie else cookies
    }
}

class LoginCookies : CookiesStorage {
    private val storage = AcceptAllCookiesStorage()
    internal val writes = mutableListOf<Pair<Url, Cookie>>()

    override suspend fun get(requestUrl: Url) = storage.get(requestUrl)

    override suspend fun addCookie(requestUrl: Url, cookie: Cookie) {
        storage.addCookie(requestUrl, cookie)
        writes.add(requestUrl to cookie)
    }

    override fun close() = storage.close()
}
