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
import net.openid.appauth.AuthorizationException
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Interceptor
import org.compass.cng.BuildConfig
import org.compass.cng.data.server.AndroidKeystoreCredentialCipher
import org.json.JSONObject

internal data class RequestAccount(val subject: String)

internal fun withinApi(base: HttpUrl, target: HttpUrl): Boolean =
    base.isHttps && target.isHttps && target.host == base.host && target.port == base.port &&
        target.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/")

internal class SessionExpired : IOException("Sessione scaduta. Accedi a Compass.")

internal open class LoginFailure(message: String) : IOException(message)

internal fun loginMessage(stage: String, oauthError: String?, cause: Throwable?): String {
    val detail = when {
        generateSequence(cause) { it.cause }.any { it is javax.net.ssl.SSLException } ->
            "Verifica il certificato HTTPS di Keycloak."
        generateSequence(cause) { it.cause }.any { it is java.net.UnknownHostException } ->
            "Il telefono non riesce a risolvere il nome del server Keycloak."
        generateSequence(cause) { it.cause }.any { it is java.net.SocketTimeoutException } ->
            "Keycloak non ha risposto in tempo."
        oauthError == "invalid_scope" -> "Verifica che il client possa richiedere compass:access e gli scope opzionali configurati."
        oauthError in setOf("invalid_client", "unauthorized_client") ->
            "Verifica l’ID del client pubblico e l’abilitazione del flusso di autorizzazione."
        oauthError == "invalid_grant" -> "La sessione di accesso è scaduta o è stata rifiutata. Riprova."
        oauthError == "access_denied" -> "Keycloak ha negato l’accesso."
        else -> null
    }
    return listOfNotNull(stage, detail).joinToString(" ")
}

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
    private var pendingRotation = false

    init {
        if (enabled) restore()
    }

    private fun restore() {
        try {
            val encrypted = preferences.getString("session", null) ?: return
            val stored = JSONObject(cipher.decrypt(encrypted))
            require(stored.getString("issuer") == issuer && stored.getString("client") == clientId)
            val restored = AuthState.jsonDeserialize(stored.getJSONObject("state"))
            require(trusted(requireNotNull(restored.authorizationServiceConfiguration)) && restored.isAuthorized)
            val subject = stored.getString("subject").also { require(it.isNotBlank()) }
            state = restored
            account.value = subject
        } catch (_: Exception) {
            // A temporarily unavailable keystore must not erase a recoverable grant.
        }
    }

    suspend fun restoreIfNeeded() = withContext(Dispatchers.IO) {
        lock.withLock { if (state == null) restore() }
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

    suspend fun loginIntent(requestOffline: Boolean = true): Intent {
        val config = suspendCancellableCoroutine<AuthorizationServiceConfiguration> { continuation ->
            AuthorizationServiceConfiguration.fetchFromIssuer(Uri.parse(issuer)) { result, failure ->
                if (result != null) continuation.resume(result)
                else continuation.resumeWithException(LoginFailure(loginMessage("Impossibile leggere la configurazione del realm Keycloak.", failure?.error, failure)))
            }
        }
        if (!trusted(config)) throw LoginFailure("Issuer o indirizzi HTTPS pubblicati da Keycloak diversi da quelli configurati.")
        val scopes = mutableListOf("openid", "compass:access")
        if (requestOffline && BuildConfig.COMPASS_OIDC_OFFLINE_ACCESS &&
            config.discoveryDoc?.scopesSupported?.contains("offline_access") == true) {
            scopes.add("offline_access")
        }
        val request = AuthorizationRequest.Builder(config, clientId, ResponseTypeValues.CODE, redirect)
            .setScopes(scopes).build()
        check(request.codeVerifierChallengeMethod == "S256")
        withContext(Dispatchers.IO) {
            if (!preferences.edit().putString("pending", request.state)
                    .putBoolean("pendingOffline", "offline_access" in scopes).commit())
                throw LoginFailure("Impossibile salvare la richiesta di accesso sul telefono.")
        }
        return service.getAuthorizationRequestIntent(request)
    }

    fun retryWithoutOfflineScope(intent: Intent): Boolean =
        AuthorizationException.fromIntent(intent)?.error == "invalid_scope" &&
            preferences.getBoolean("pendingOffline", false)

    private suspend fun exchange(request: TokenRequest): TokenResponse =
        suspendCancellableCoroutine { continuation ->
            service.performTokenRequest(request) { response, error ->
                if (response != null) continuation.resume(response)
                else continuation.resumeWithException(TokenFailure(error))
            }
        }

    private class TokenFailure(error: AuthorizationException?) : LoginFailure(
        loginMessage("Scambio del codice con Keycloak non riuscito.", error?.error, error)
    ) {
        val invalidGrant = error?.error == "invalid_grant"
    }

    suspend fun finishLogin(intent: Intent) = withContext(Dispatchers.IO) {
        lock.withLock {
            AuthorizationException.fromIntent(intent)?.let { failure ->
                if (failure == AuthorizationException.GeneralErrors.USER_CANCELED_AUTH_FLOW)
                    throw LoginFailure("Accesso annullato.")
                throw LoginFailure(loginMessage("Autorizzazione nel browser non riuscita.", failure.error, failure))
            }
            val response = AuthorizationResponse.fromIntent(intent) ?: throw LoginFailure("Risposta di accesso assente.")
            val pending = preferences.getString("pending", null)
            if (pending == null || pending != response.state || response.request.state != pending)
                throw LoginFailure("La risposta del browser non corrisponde alla richiesta. Ripeti l’accesso.")
            check(preferences.edit().remove("pending").remove("pendingOffline").commit())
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
        try {
            if (!preferences.edit().putString("session", cipher.encrypt(stored.toString())).commit())
                throw IOException("Salvataggio sessione non riuscito.")
        } catch (failure: java.security.GeneralSecurityException) {
            throw IOException("Archivio credenziali non disponibile.", failure)
        }
        pendingRotation = false
        state = fresh
        account.value = subject
    }

    private fun clear() {
        pendingRotation = false
        state = null
        account.value = null
        if (!preferences.edit().clear().commit()) throw IOException("Rimozione della sessione non riuscita.")
    }

    private val revocationClient by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
    }

    private fun revoke(config: AuthorizationServiceConfiguration, token: String) {
        val url = config.discoveryDoc?.docJson?.optString("revocation_endpoint").orEmpty()
        val endpoint = url.toHttpUrlOrNull()
        val origin = issuer.toHttpUrl()
        if (endpoint == null || !endpoint.isHttps || endpoint.host != origin.host ||
            endpoint.port != origin.port || endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty())
            throw IOException("Endpoint di revoca non valido.")
        val body = FormBody.Builder().add("client_id", clientId).add("token", token)
            .add("token_type_hint", "refresh_token").build()
        revocationClient.newCall(Request.Builder().url(endpoint).post(body).build()).execute().use {
            if (!it.isSuccessful) throw IOException("Revoca rifiutata.")
        }
    }

    suspend fun logout(): Intent? = withContext(Dispatchers.IO) {
        lock.withLock {
            val old = state
            clear()
            val config = old?.authorizationServiceConfiguration ?: return@withLock null
            old.refreshToken?.let {
                try { revoke(config, it) } catch (_: IOException) {
                    throw LoginFailure("Sessione rimossa dal telefono. Revoca il consenso Compass nella console account Keycloak.")
                }
            }
            if (config.endSessionEndpoint == null) return@withLock null
            service.getEndSessionRequestIntent(EndSessionRequest.Builder(config)
                .setIdTokenHint(old.idToken).setAdditionalParameters(mapOf("client_id" to clientId))
                .setPostLogoutRedirectUri(redirect).build())
        }
    }

    private val tokens = SessionTokens(lock,
        current = {
            val current = state
            val subject = account.value
            if (current == null || subject == null) null
            else {
                if (pendingRotation) persist(current, subject)
                BearerGrant(subject, current, current.accessToken)
            }
        },
        expiring = { state?.needsTokenRefresh == true },
        refresh = {
            val fresh = state ?: throw SessionExpired()
            if (fresh.refreshToken == null) {
                clear()
                throw SessionExpired()
            }
            try {
                fresh.update(exchange(fresh.createTokenRefreshRequest()), null)
                pendingRotation = true
                persist(fresh, requireNotNull(account.value))
            } catch (failure: TokenFailure) {
                if (failure.invalidGrant) {
                    clear()
                    throw SessionExpired()
                }
                throw failure
            }
        },
    )

    fun interceptor() = Interceptor { chain ->
        val request = chain.request()
        if (!enabled) return@Interceptor chain.proceed(request)
        if (!withinApi(api, request.url)) throw IOException("Origine API non autorizzata.")
        if (request.url == api.resolve("health/live")) return@Interceptor chain.proceed(request)
        authorizedCall(chain) { rejected ->
            runBlocking { tokens.get(request.tag(RequestAccount::class.java), rejected) }
        }
    }
}

internal fun authorizedCall(chain: Interceptor.Chain, token: (BearerGrant?) -> BearerGrant): okhttp3.Response {
    val request = chain.request()
    fun send(grant: BearerGrant) = chain.proceed(request.newBuilder()
        .header("Authorization", "Bearer " + (grant.token ?: throw SessionExpired())).build())
    val first = token(null)
    val response = send(first)
    if (response.code != 401 || request.body?.isOneShot() == true || request.body?.isDuplex() == true)
        return response
    response.close()
    return send(token(first))
}


// The identity object stays stable through rotation and changes on every login.
internal class BearerGrant(val subject: String, val identity: Any, val token: String?)

internal class SessionTokens(
    private val lock: Mutex,
    private val current: () -> BearerGrant?,
    private val expiring: () -> Boolean,
    private val refresh: suspend () -> Unit,
) {
    suspend fun get(expected: RequestAccount?, rejected: BearerGrant?): BearerGrant = lock.withLock {
        val grant = current() ?: throw SessionExpired()
        if (grant.subject != expected?.subject || (rejected != null && rejected.identity !== grant.identity))
            throw SessionExpired()
        if (grant.token == null || expiring() || (rejected != null && rejected.token == grant.token)) {
            refresh()
            current() ?: throw SessionExpired()
        } else grant
    }
}
