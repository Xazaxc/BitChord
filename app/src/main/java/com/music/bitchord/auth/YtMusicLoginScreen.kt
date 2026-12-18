package com.music.bitchord.auth

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.web.QuietWebChromeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

private const val MUSIC_ORIGIN = "https://music.youtube.com"

private const val LOGIN_URL =
    "https://accounts.google.com/ServiceLogin" +
        "?ltmpl=music&service=youtube&prompt=select_account" +
        "&continue=https%3A%2F%2Fmusic.youtube.com%2F"

private const val TAG = "BitChord"

private val BannerSurfaceColor = Color(0xFF1C1C22)
private val BannerDividerColor = Color(0xFF33333D)
private val BannerTitleColor = Color(0xFFF3F4F6)
private val BannerSubtitleColor = Color(0xFFB3B6C2)
private val BannerErrorColor = Color(0xFFFF8A80)
private val BannerButtonBorderColor = Color(0xFF5A5E70)
private val BannerButtonFillColor = Color(0xFF282934)

private fun loginUrlForEmail(email: String?): String =
    if (email.isNullOrBlank()) LOGIN_URL
    else "$LOGIN_URL&Email=${Uri.encode(email)}"

/**
 * In-app Google sign-in for YouTube Music, and the way to change which channel
 * it listens as.
 *
 * In [WebSessionMode.SIGN_IN] on phone builds (where [FirebaseGoogleSignInBridge.delegate]
 * is registered by `DriveBackup.init`), listeners can select/verify their Google
 * account through Firebase Authentication + Jetpack Credential Manager. The verified
 * account is saved in [AuthStore] separately from YouTube Music's WebView cookies
 * and passed as an `Email` login hint so Google's sign-in page pre-selects the
 * account cleanly without conflicting with `SAPISID` / `__Secure-3PAPISID` cookie
 * capture or multi-channel selection.
 *
 * Kept free of direct `DriveAuth`, Firebase, and Material 3 imports so the `:tv`
 * module (which compiles this file directly from `app/`) stays 100% compatible.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YtMusicLoginScreen(
    mode: WebSessionMode,
    /** Cookie snapshot to install before opening an existing account's channel picker. */
    initialCookie: String? = null,
    onCaptured: (CapturedSession) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Raise to take the session from the page as it stands. Ignored at its
     * initial value, so arriving on the screen doesn't capture anything.
     */
    captureRequest: Int = 0,
    /** Told when a capture was asked for and there was no session to take. */
    onCaptureUnavailable: () -> Unit = {},
    /** True once a signed-in YouTube Music page is available for confirmation. */
    onPageReady: (Boolean) -> Unit = {},
    /** For a host that needs the WebView set up differently — the TV app, for its remote. */
    configureWebView: (WebView) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val authStore = remember(context) { AuthStore(context.applicationContext) }
    val firebaseDelegate = FirebaseGoogleSignInBridge.delegate

    var webView by remember { mutableStateOf<WebView?>(null) }
    var onMusicOrigin by remember { mutableStateOf(false) }
    var showWebView by remember(mode, firebaseDelegate) {
        mutableStateOf(mode != WebSessionMode.SIGN_IN || firebaseDelegate == null)
    }
    var firebaseAccount by remember(firebaseDelegate) {
        mutableStateOf(firebaseDelegate?.currentAccount())
    }
    var verifyingGoogle by remember { mutableStateOf(false) }
    var firebaseError by remember { mutableStateOf<String?>(null) }
    var autoCapturedOnce by remember { mutableStateOf(false) }
    var silentYtmSync by remember { mutableStateOf(false) }

    val currentOnCaptured by rememberUpdatedState(onCaptured)
    val currentOnUnavailable by rememberUpdatedState(onCaptureUnavailable)
    val currentOnPageReady by rememberUpdatedState(onPageReady)

    // Silently restore an already-authorized Firebase Google account on sign-in open
    LaunchedEffect(mode, firebaseDelegate) {
        if (mode != WebSessionMode.SIGN_IN || firebaseDelegate == null) return@LaunchedEffect
        val restored = firebaseDelegate.attemptAutoSignIn(context)
        if (restored != null) {
            firebaseAccount = restored
            authStore.setFirebaseGoogleAccount(restored.uid, restored.email, restored.displayName)
            val existingCookies = CookieManager.getInstance().getCookie(MUSIC_ORIGIN)
            if (existingCookies != null && AuthStore.hasApiSid(existingCookies)) {
                silentYtmSync = true
            }
        }
    }

    LaunchedEffect(captureRequest) {
        if (captureRequest == 0) return@LaunchedEffect
        val view = webView
        if (view == null) currentOnUnavailable()
        else captureFrom(view, currentOnCaptured, currentOnUnavailable)
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (mode == WebSessionMode.SIGN_IN && firebaseDelegate != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BannerSurfaceColor)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    BasicText(
                        text = if (firebaseAccount != null) {
                            "Akun Google terverifikasi"
                        } else {
                            "Pilih akun Google via Firebase"
                        },
                        style = TextStyle(
                            color = BannerTitleColor,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BasicText(
                        text = firebaseError
                            ?: firebaseAccount?.email
                            ?: "Verifikasi akun Google sebelum login YouTube Music",
                        style = TextStyle(
                            color = if (firebaseError != null) BannerErrorColor else BannerSubtitleColor,
                            fontSize = 12.sp,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                val buttonShape = RoundedCornerShape(20.dp)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(buttonShape)
                        .background(BannerButtonFillColor)
                        .border(1.dp, BannerButtonBorderColor, buttonShape)
                        .clickable(
                            enabled = !verifyingGoogle,
                            role = Role.Button,
                            onClick = {
                                if (verifyingGoogle) return@clickable
                                firebaseError = null
                                verifyingGoogle = true
                                scope.launch {
                                    try {
                                        when (val result = firebaseDelegate.signInWithGoogle(context)) {
                                            is FirebaseGoogleSignInResult.Success -> {
                                                firebaseAccount = result.account
                                                authStore.setFirebaseGoogleAccount(
                                                    result.account.uid,
                                                    result.account.email,
                                                    result.account.displayName,
                                                )
                                                if (!onMusicOrigin) {
                                                    webView?.loadUrl(loginUrlForEmail(result.account.email))
                                                }
                                            }
                                            FirebaseGoogleSignInResult.Cancelled -> Unit
                                            is FirebaseGoogleSignInResult.Error -> {
                                                firebaseError = result.message
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        firebaseError = e.localizedMessage ?: "Gagal verifikasi akun Google"
                                    } finally {
                                        verifyingGoogle = false
                                    }
                                }
                            },
                        )
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("ytmusic_firebase_google_button"),
                ) {
                    BasicText(
                        text = when {
                            verifyingGoogle -> "Memverifikasi…"
                            firebaseAccount != null -> "Ganti Akun"
                            else -> "Pilih Google"
                        },
                        style = TextStyle(
                            color = BannerTitleColor,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(BannerDividerColor),
            )
        }

        if (!showWebView && mode == WebSessionMode.SIGN_IN && firebaseDelegate != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(BannerSurfaceColor)
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BasicText(
                        text = if (firebaseAccount != null) "Akun Google Siap" else "Masuk ke BitChord",
                        style = TextStyle(
                            color = BannerTitleColor,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    BasicText(
                        text = if (firebaseAccount != null) {
                            "${firebaseAccount?.email} terverifikasi via Firebase. Hubungkan sinkronisasi YouTube Music agar riwayat & library tersinkron 2 arah."
                        } else {
                            "Verifikasi akun Google langsung via Firebase tanpa dialihkan ke browser."
                        },
                        style = TextStyle(
                            color = BannerSubtitleColor,
                            fontSize = 14.sp,
                        ),
                    )
                    Spacer(Modifier.height(6.dp))
                    val primaryShape = RoundedCornerShape(24.dp)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(primaryShape)
                            .background(Color(0xFFFA2D48))
                            .clickable(
                                enabled = !verifyingGoogle,
                                role = Role.Button,
                                onClick = {
                                    if (verifyingGoogle) return@clickable
                                    firebaseError = null
                                    verifyingGoogle = true
                                    scope.launch {
                                        try {
                                            when (val result = firebaseDelegate.signInWithGoogle(context)) {
                                                is FirebaseGoogleSignInResult.Success -> {
                                                    firebaseAccount = result.account
                                                    authStore.setFirebaseGoogleAccount(
                                                        result.account.uid,
                                                        result.account.email,
                                                        result.account.displayName,
                                                    )
                                                    val existingCookies = CookieManager.getInstance().getCookie(MUSIC_ORIGIN)
                                                    if (existingCookies != null && AuthStore.hasApiSid(existingCookies)) {
                                                        silentYtmSync = true
                                                    }
                                                }
                                                FirebaseGoogleSignInResult.Cancelled -> Unit
                                                is FirebaseGoogleSignInResult.Error -> {
                                                    firebaseError = result.message
                                                }
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            firebaseError = e.localizedMessage ?: "Gagal verifikasi akun Google"
                                        } finally {
                                            verifyingGoogle = false
                                        }
                                    }
                                },
                            )
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        BasicText(
                            text = when {
                                verifyingGoogle -> "Memverifikasi…"
                                firebaseAccount != null -> "Ganti Akun Google (Firebase)"
                                else -> "Masuk dengan Google (Firebase)"
                            },
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                    val secondaryShape = RoundedCornerShape(24.dp)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(secondaryShape)
                            .background(BannerButtonFillColor)
                            .border(1.dp, BannerButtonBorderColor, secondaryShape)
                            .clickable(role = Role.Button) { showWebView = true }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        BasicText(
                            text = if (firebaseAccount != null) {
                                "Sinkronkan YouTube Music (In-App)"
                            } else {
                                "Hubungkan YouTube Music (In-App)"
                            },
                            style = TextStyle(
                                color = BannerTitleColor,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                }
            }
            if (silentYtmSync) {
                AndroidView(
                    modifier = Modifier.width(1.dp).height(1.dp),
                    factory = { viewContext ->
                        WebView(viewContext).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            webChromeClient = QuietWebChromeClient()
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    val cookies = CookieManager.getInstance().getCookie(MUSIC_ORIGIN)
                                    if (!autoCapturedOnce && view != null && url?.startsWith(MUSIC_ORIGIN) == true &&
                                        cookies != null && AuthStore.hasApiSid(cookies)
                                    ) {
                                        autoCapturedOnce = true
                                        captureFrom(view, currentOnCaptured) {
                                            silentYtmSync = false
                                            autoCapturedOnce = false
                                        }
                                    }
                                }
                            }
                            loadUrl("$MUSIC_ORIGIN/")
                        }
                    },
                )
            }
        } else {
        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            factory = { viewContext ->
                if (mode == WebSessionMode.SIGN_IN) {
                    BrowserSession.clearGoogleCookies()
                } else initialCookie?.let(BrowserSession::installGoogleCookies)
                WebView(viewContext).apply {
                    if (mode == WebSessionMode.SIGN_IN) {
                        clearCache(true)
                        clearHistory()
                        clearFormData()
                    }
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webChromeClient = QuietWebChromeClient()
                    configureWebView(this)

                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            // Reaching the Music origin only enables confirmation.
                            // A multi-channel login can still be waiting for the
                            // listener to choose an identity on this very page.
                            val atMusic = url?.startsWith(MUSIC_ORIGIN) == true
                            onMusicOrigin = atMusic
                            currentOnPageReady(atMusic)
                            val cookies = CookieManager.getInstance().getCookie(MUSIC_ORIGIN)
                            if (mode == WebSessionMode.SIGN_IN && !autoCapturedOnce && view != null &&
                                atMusic && cookies != null && AuthStore.hasApiSid(cookies)
                            ) {
                                autoCapturedOnce = true
                                captureFrom(view, currentOnCaptured) {
                                    autoCapturedOnce = false
                                }
                            }
                        }
                    }

                    webView = this
                    val startUrl = if (mode == WebSessionMode.SIGN_IN) {
                        loginUrlForEmail(firebaseAccount?.email ?: authStore.firebaseEmail)
                    } else {
                        "$MUSIC_ORIGIN/"
                    }
                    loadUrl(startUrl)
                }
            },
        )
        }
    }
}

/**
 * Takes the session from [view], if it is holding one.
 *
 * @return whether there was one to take. False means the cookie jar has no
 *   signing secret in it yet — the page is mid-login, or is not a YouTube page
 *   at all — and the caller should leave the screen open rather than saving
 *   something that cannot sign a request. See [AuthStore.hasApiSid].
 */
private fun captureFrom(
    view: WebView,
    onCaptured: (CapturedSession) -> Unit,
    onUnavailable: () -> Unit,
) {
    val cookies = CookieManager.getInstance().getCookie(MUSIC_ORIGIN)
    if (cookies == null || !AuthStore.hasApiSid(cookies)) {
        onUnavailable()
        return
    }
    // Flushed here rather than left to the WebView's own schedule: the screen
    // is usually closing in the next frame, and a cookie jar written after
    // that is a jar the next sign-in reads instead of this one.
    CookieManager.getInstance().flush()

    view.evaluateJavascript(YTCFG_PROBE) { raw ->
        val config = raw.parseConfig()
        val loggedIn = config?.get("loggedIn").let {
            it is JsonPrimitive && it.content == "true"
        }
        if (config == null || !loggedIn) {
            Log.w(TAG, "confirmation requested before the page exposed a signed-in identity")
            onUnavailable()
            return@evaluateJavascript
        }
        val pageId = config.string("pageId")
        onCaptured(
            CapturedSession(
                cookie = cookies,
                // A delegated identity is the most specific answer the live
                // page can give. Otherwise normalise its DATASYNC_ID.
                dataSyncId = pageId ?: normalizeDataSyncId(config.string("dataSyncId")),
                pageId = pageId,
                authUser = config.string("authUser"),
                visitorData = config.string("visitorData"),
                clientVersion = config.string("clientVersion"),
                loggedIn = true,
            ),
        )
    }
}

/**
 * The identity of the page as the page itself has it.
 *
 * Returns an object rather than a string so the WebView serialises it — a
 * probe that stringified its own result would come back double-encoded. A page
 * without `ytcfg` (an error page, a redirect that hasn't landed) returns null,
 * which is a fine answer and not an error.
 */
private const val YTCFG_PROBE = """
(function () {
  try {
    if (!window.ytcfg || !window.ytcfg.get) return null;
    var get = function (key) {
      var value = window.ytcfg.get(key);
      return (value === undefined || value === null || value === '') ? null : String(value);
    };
    return {
      loggedIn: String(!!window.ytcfg.get('LOGGED_IN')),
      pageId: get('DELEGATED_SESSION_ID'),
      dataSyncId: get('DATASYNC_ID'),
      authUser: get('SESSION_INDEX'),
      visitorData: get('VISITOR_DATA'),
      clientVersion: get('INNERTUBE_CLIENT_VERSION')
    };
  } catch (e) {
    return null;
  }
})()
"""

private val json = Json { ignoreUnknownKeys = true }

/** The probe's result, or null for anything that isn't the object it promises. */
private fun String?.parseConfig(): JsonObject? =
    this?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
