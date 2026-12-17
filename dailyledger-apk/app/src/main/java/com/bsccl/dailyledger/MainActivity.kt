package com.bsccl.dailyledger

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    companion object {
        // Main server (the VM). Always tried first.
        const val VM_URL = "https://app.bsccl.com/dailyledger/"

        // Standby copy on the local desktop. Used only when the VM does not answer.
        const val DESKTOP_LAN_URL = "https://192.168.30.48:9697/dailyledger/"
        const val DESKTOP_PUBLIC_URL = "https://163.47.80.62:9697/dailyledger/"
        val DESKTOP_HOSTS = setOf("192.168.30.48", "163.47.80.62")

        // SHA-256 fingerprint of the desktop's self-signed certificate.
        // Only this exact certificate is accepted for the desktop addresses.
        const val DESKTOP_CERT_SHA256 = "F62C383A068C248C9028231441770DE300A151D10ED3768FEACFB2A3EC0628DF"

        // Minimum gap between automatic server re-selections (avoids loops).
        const val RECHOOSE_MIN_GAP_MS = 15000L
    }

    private lateinit var webView: WebView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var progressBar: View
    private lateinit var errorView: View
    private var lastChoose = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        progressBar = findViewById(R.id.progressBar)
        errorView = findViewById(R.id.errorView)

        findViewById<View>(R.id.retryButton).setOnClickListener {
            chooseAndLoad()
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                progressBar.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                progressBar.visibility = View.GONE
                swipeRefresh.isRefreshing = false
            }

            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                super.onReceivedError(view, errorCode, description, failingUrl)
                rechoose()
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                val code = errorResponse?.statusCode ?: 0
                if (request?.isForMainFrame == true && code in 502..504) {
                    rechoose()
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                val host = try {
                    URI(error?.url ?: "").host
                } catch (e: Exception) {
                    null
                }
                if (host != null && host in DESKTOP_HOSTS && certMatches(error)) {
                    handler?.proceed()
                } else {
                    handler?.cancel()
                }
            }
        }

        swipeRefresh.setOnRefreshListener {
            if (webView.url == null) chooseAndLoad() else webView.reload()
        }

        chooseAndLoad()
    }

    // Try the VM first, then the desktop (office network, then public address).
    private fun chooseAndLoad() {
        lastChoose = System.currentTimeMillis()
        errorView.visibility = View.GONE
        progressBar.visibility = View.VISIBLE
        thread {
            val target: String? = when {
                probe(VM_URL, false, 5000) -> VM_URL
                probe(DESKTOP_LAN_URL, true, 2000) -> DESKTOP_LAN_URL
                probe(DESKTOP_PUBLIC_URL, true, 5000) -> DESKTOP_PUBLIC_URL
                else -> null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (target == null) {
                    showError()
                } else {
                    webView.visibility = View.VISIBLE
                    webView.loadUrl(target)
                }
            }
        }
    }

    private fun rechoose() {
        if (System.currentTimeMillis() - lastChoose > RECHOOSE_MIN_GAP_MS) {
            chooseAndLoad()
        } else {
            showError()
        }
    }

    private fun showError() {
        progressBar.visibility = View.GONE
        swipeRefresh.isRefreshing = false
        webView.visibility = View.GONE
        errorView.visibility = View.VISIBLE
    }

    // True if the server answers with anything other than a server error.
    private fun probe(baseUrl: String, pinned: Boolean, timeoutMs: Int): Boolean {
        return try {
            val conn = URL(baseUrl).openConnection() as HttpsURLConnection
            if (pinned) {
                conn.sslSocketFactory = pinnedSocketFactory()
                conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            val code = conn.responseCode
            conn.disconnect()
            code < 500
        } catch (e: Exception) {
            false
        }
    }

    private fun pinnedSocketFactory(): SSLSocketFactory {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty() || sha256Hex(chain[0].encoded) != DESKTOP_CERT_SHA256) {
                    throw CertificateException("Certificate does not match the pinned one")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return context.socketFactory
    }

    private fun certMatches(error: SslError?): Boolean {
        val cert = error?.certificate ?: return false
        val der = SslCertificate.saveState(cert)?.getByteArray("x509-certificate") ?: return false
        return sha256Hex(der) == DESKTOP_CERT_SHA256
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02X".format(it) }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
