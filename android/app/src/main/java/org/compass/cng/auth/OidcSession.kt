package org.compass.cng.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.EndSessionRequest
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import org.compass.cng.BuildConfig
import org.compass.cng.data.server.AndroidKeystoreCredentialCipher
import org.json.JSONObject

internal data class RequestAccount(val subject: String)

internal fun withinApi(base: HttpUrl, target: HttpUrl): Boolean =
    base.isHttps && target.isHttps && target.host == base.host && target.port == base.port &&
        target.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/")

class OidcSession(context: Context) {
    val enabled = BuildConfig.COMPASS_OIDC_ENABLED
    private val app = context.applicationContext
    private val service by lazy { AuthorizationService(app) }
    private val preferences = app.getSharedPreferences("compass_oidc", Context.MODE_PRIVATE)
    private val cipher = AndroidKeystoreCredentialCipher()
    private val issuer = BuildConfig.COMPASS_OIDC_ISSUER
    private val clientId = BuildConfig.COMPASS_OIDC_CLIENT_ID
    private val redirect = Uri.parse("${app.packageName}.oauth:/callback")
    private val lock = Mutex()
    private val account = MutableStateFlow<String?>(null)
    val activeAccount = account.asStateFlow()
    private val api = BuildConfig.COMPASS_API_BASE_URL.toHttpUrl()
    private var state: AuthState? = null

    init {
        if (enabled) {
            runCatching {
                val encrypted = preferences.getString("session", null) ?: return@runCatching
                val stored = JSONObject(cipher.decrypt(encrypted))
                require(stored.getString("issuer") == issuer && stored.getString("client") == clientId)
                val restored = AuthState.jsonDeserialize(stored.getJSONObject("state"))
                require(trusted(requireNotNull(restored.authorizationServiceConfiguration)) && restored.isAuthorized)
                state = restored
                account.value = stored.getString("subject")
            }.onFailure { preferences.edit().remove("session").apply() }
        }
    }

    fun subject(): String? = account.value

    private fun trusted(config: AuthorizationServiceConfiguration): Boolean {
        val origin = issuer.toHttpUrl()
        return config.discoveryDoc?.issuer == issuer &&
            listOfNotNull(config.authorizationEndpoint, config.tokenEndpoint, config.endSessionEndpoint)
                .all { uri ->
                    val endpoint = uri.toString().toHttpUrl()
                    endpoint.isHttps && endpoint.host == origin.host && endpoint.port == origin.port &&
                        endpoint.username.isEmpty() && endpoint.password.isEmpty()
                }
    }

    suspend fun loginIntent(): Intent {
        val config = suspendCancellableCoroutine<AuthorizationServiceConfiguration> { continuation ->
            AuthorizationServiceConfiguration.fetchFromIssuer(Uri.parse(issuer)) { result, _ ->
                if (result != null) continuation.resume(result)
                else continuation.resumeWithException(IOException("Accesso indisponibile."))
            }
        }
        check(trusted(config))
        val request = AuthorizationRequest.Builder(config, clientId, ResponseTypeValues.CODE, redirect)
            .setScopes("openid", "compass:access").setPrompt("select_account").build()
        check(request.codeVerifierChallengeMethod == "S256")
        check(preferences.edit().putString("pending", request.state).commit())
        return service.getAuthorizationRequestIntent(request)
    }

    private suspend fun exchange(request: TokenRequest): TokenResponse =
        suspendCancellableCoroutine { continuation ->
            service.performTokenRequest(request) { response, error ->
                if (response != null) continuation.resume(response)
                else continuation.resumeWithException(TokenFailure(error?.error == "invalid_grant"))
            }
        }

    private class TokenFailure(val invalidGrant: Boolean) : IOException("Accesso indisponibile.")

    suspend fun finishLogin(intent: Intent) = withContext(Dispatchers.IO) {
        lock.withLock {
            val response = AuthorizationResponse.fromIntent(intent) ?: error("Accesso annullato.")
            val pending = preferences.getString("pending", null)
            require(pending != null && pending == response.state && response.request.state == pending)
            check(preferences.edit().remove("pending").commit())
            require(response.request.clientId == clientId && response.request.redirectUri == redirect &&
                trusted(response.request.configuration) && response.request.codeVerifierChallengeMethod == "S256")
            val fresh = AuthState(response, exchange(response.createTokenExchangeRequest()), null)
            val subject = requireNotNull(fresh.parsedIdToken?.subject).also { require(it.isNotBlank()) }
            persist(fresh, subject)
        }
    }

    private fun persist(fresh: AuthState, subject: String) {
        val stored = JSONObject().put("issuer", issuer).put("client", clientId)
            .put("subject", subject).put("state", fresh.jsonSerialize())
        check(preferences.edit().putString("session", cipher.encrypt(stored.toString())).commit())
        state = fresh
        account.value = subject
    }

    private fun clear() {
        state = null
        account.value = null
        check(preferences.edit().clear().commit())
    }

    suspend fun logout(): Intent? = withContext(Dispatchers.IO) {
        lock.withLock {
            val old = state
            clear()
            val config = old?.authorizationServiceConfiguration ?: return@withLock null
            if (config.endSessionEndpoint == null) return@withLock null
            service.getEndSessionRequestIntent(EndSessionRequest.Builder(config)
                .setIdTokenHint(old.idToken).setPostLogoutRedirectUri(redirect).build())
        }
    }

    private suspend fun accessToken(expected: RequestAccount?): String = lock.withLock {
        if (expected == null || expected.subject != account.value) throw IOException("Sessione cambiata.")
        val fresh = state ?: throw IOException("Accedi per usare Compass.")
        if (fresh.needsTokenRefresh) {
            if (fresh.refreshToken == null) {
                clear()
                throw IOException("Sessione scaduta.")
            }
            try {
                fresh.update(exchange(fresh.createTokenRefreshRequest()), null)
                persist(fresh, requireNotNull(account.value))
            } catch (failure: TokenFailure) {
                if (failure.invalidGrant) clear()
                throw failure
            }
        }
        fresh.accessToken ?: throw IOException("Sessione scaduta.")
    }

    fun interceptor() = Interceptor { chain ->
        val request = chain.request()
        if (!enabled) return@Interceptor chain.proceed(request)
        if (!withinApi(api, request.url)) throw IOException("Origine API non autorizzata.")
        if (request.url == api.resolve("health/live")) return@Interceptor chain.proceed(request)
        val token = runBlocking { accessToken(request.tag(RequestAccount::class.java)) }
        val response = chain.proceed(request.newBuilder().header("Authorization", "Bearer " + token).build())
        if (response.code == 401) runBlocking {
            lock.withLock { if (state?.accessToken == token) clear() }
        }
        response
    }
}
