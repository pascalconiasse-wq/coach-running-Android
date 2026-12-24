package fr.coach.running

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * Compte COROS (accès libre « COROS MCP ») : connexion par la page de COROS dans le navigateur, puis appels
 * pour créer une séance sur le calendrier. Le mot de passe n'est jamais vu par l'appli ; les jetons restent
 * dans un fichier privé, exclu des sauvegardes Android.
 */
class CorosBridge(private val act: Activity, private val web: WebView) {
    private val gateway = "https://mcp.coros.com"
    private val redirect = "http://127.0.0.1:43123/callback"
    private val scopes = "openid offline_access mcp.tools"
    private val appName = "Coach Running"
    private val exec = Executors.newSingleThreadExecutor()
    private val file get() = File(act.noBackupFilesDir, "coros.json")
    @Volatile private var loginRun = 0

    private class Rep(val code: Int, val body: String, val type: String, val location: String?)

    private fun load(): JSONObject? = try { if (file.exists()) JSONObject(file.readText()) else null } catch (e: Exception) { null }
    private fun emit(kind: String, o: JSONObject) {
        o.put("kind", kind)
        act.runOnUiThread { web.evaluateJavascript("window.onCoros&&onCoros(" + JSONObject.quote(o.toString()) + ")", null) }
    }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun form(vararg p: Pair<String, String>) = p.joinToString("&") { enc(it.first) + "=" + enc(it.second) }
    private fun rnd(n: Int): String {
        val b = ByteArray(n); SecureRandom().nextBytes(b)
        return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
    /** On ne parle qu'aux serveurs de COROS, en https. */
    private fun corosHost(u: String): Boolean = try {
        val x = Uri.parse(u); x.scheme == "https" && (x.host == "coros.com" || x.host?.endsWith(".coros.com") == true)
    } catch (e: Exception) { false }

    private fun http(method: String, url: String, body: String?, type: String?, headers: Map<String, String> = emptyMap(), cookies: MutableMap<String, String>? = null): Rep {
        if (!corosHost(url)) throw Exception("adresse inattendue")
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.instanceFollowRedirects = false
            c.connectTimeout = 15000; c.readTimeout = 40000
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (!cookies.isNullOrEmpty()) c.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { it.key + "=" + it.value })
            if (method == "POST") {
                c.doOutput = true
                if (type != null) c.setRequestProperty("Content-Type", type)
                c.outputStream.use { it.write((body ?: "").toByteArray()) }
            }
            val code = c.responseCode
            if (cookies != null) c.headerFields.filterKeys { it != null && it.equals("Set-Cookie", true) }.values.flatten().forEach {
                val kv = it.substringBefore(";"); if (kv.contains("=")) cookies[kv.substringBefore("=").trim()] = kv.substringAfter("=").trim()
            }
            val st = if (code >= 400) c.errorStream else c.inputStream
            val txt = st?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return Rep(code, txt, c.contentType ?: "", c.getHeaderField("Location"))
        } finally { c.disconnect() }
    }

    /** Réponse JSON simple, ou dernier message d'un flux « text/event-stream ». */
    private fun parse(r: Rep): JSONObject {
        var t = r.body.trim()
        if (r.type.contains("text/event-stream")) {
            val ev = ArrayList<String>(); val cur = ArrayList<String>()
            for (l in t.lines()) { if (l.isBlank()) { if (cur.isNotEmpty()) { ev.add(cur.joinToString("\n")); cur.clear() } } else if (l.startsWith("data:")) cur.add(l.substring(5).trimStart()) }
            if (cur.isNotEmpty()) ev.add(cur.joinToString("\n"))
            t = ev.lastOrNull() ?: "{}"
        }
        return if (t.isEmpty()) JSONObject() else JSONObject(t)
    }

    private fun need(step: String, r: Rep, vararg ok: Int): JSONObject {
        if (r.code !in ok) throw Exception("$step refusée (code ${r.code})")
        return parse(r)
    }

    @JavascriptInterface
    fun status(): String = if (load() != null) "on" else "off"

    @JavascriptInterface
    fun logout() { loginRun++; file.delete() }

    @JavascriptInterface
    fun login() {
        val run = ++loginRun
        Thread {
            try {
                val jar = HashMap<String, String>()
                /* 1. serveur de la région du compte (Europe, États-Unis, Chine) */
                var issuer = gateway
                try {
                    val r = http("GET", "$gateway/.well-known/openid-configuration", null, null, cookies = jar)
                    if (r.code == 200) { val i = parse(r).optString("issuer").trimEnd('/'); if (corosHost(i)) issuer = i }
                } catch (e: Exception) { }
                /* 2. enregistrement de l'appli, sans secret */
                val reg = need("Inscription de l’appli", http("POST", "$issuer/connect/register", JSONObject()
                    .put("client_name", appName).put("redirect_uris", JSONArray().put(redirect))
                    .put("grant_types", JSONArray().put("authorization_code").put("refresh_token"))
                    .put("response_types", JSONArray().put("code")).put("scope", scopes)
                    .put("token_endpoint_auth_method", "none").toString(), "application/json", cookies = jar), 200, 201)
                val client = reg.getString("client_id")
                val verifier = rnd(32)
                val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                val state = rnd(24)
                /* 3. page de connexion COROS, ouverte dans le navigateur */
                val ses = need("Ouverture de session", http("POST", "$issuer/api/v1/cli/login-sessions", JSONObject().put("clientId", client).toString(), "application/json", cookies = jar), 200, 201)
                val url = ses.getString("loginUrl"); val sid = ses.getString("sessionId"); val poll = ses.getString("pollToken")
                val every = ses.optInt("intervalSeconds", 3).coerceIn(1, 15) * 1000L
                if (!corosHost(url)) throw Exception("page de connexion inattendue")
                act.runOnUiThread { try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { } }
                emit("wait", JSONObject())
                /* 4. on attend l'accord donné sur cette page */
                val end = System.currentTimeMillis() + 5 * 60000L
                var ticket = ""; var net = 0
                while (ticket.isEmpty()) {
                    if (run != loginRun) return@Thread
                    if (System.currentTimeMillis() > end) throw Exception("délai dépassé, recommencez")
                    Thread.sleep(every)
                    val r = try { http("POST", "$issuer/api/v1/cli/login-sessions/${enc(sid)}/claim", "", null, mapOf("X-Poll-Token" to poll), jar) }
                        catch (e: java.io.IOException) { if (++net > 20) throw e; continue }
                    val p = need("Vérification", r, 200)
                    when (p.optString("status").lowercase()) {
                        "authorized" -> ticket = p.getString("loginTicket")
                        "pending" -> { }
                        "expired" -> throw Exception("connexion expirée, recommencez")
                        else -> throw Exception("connexion refusée " + p.optString("errorCode"))
                    }
                }
                /* 5. échange contre les jetons */
                val auth = "$issuer/oauth2/authorize?" + form("response_type" to "code", "client_id" to client, "redirect_uri" to redirect, "scope" to scopes,
                    "code_challenge" to challenge, "code_challenge_method" to "S256", "resource" to "$issuer/mcp", "state" to state, "login_ticket" to ticket)
                val back = http("GET", auth, null, null, cookies = jar).location ?: throw Exception("autorisation sans réponse")
                val q = Uri.parse(back)
                if (q.getQueryParameter("state") != state) throw Exception("réponse d’autorisation inattendue")
                val code = q.getQueryParameter("code") ?: throw Exception("autorisation refusée")
                val tok = need("Autorisation", http("POST", "$issuer/oauth2/token", form("grant_type" to "authorization_code", "client_id" to client, "code" to code,
                    "redirect_uri" to redirect, "code_verifier" to verifier), "application/x-www-form-urlencoded", cookies = jar), 200)
                if (run != loginRun) return@Thread
                save(tok, client, issuer, "")
                emit("login", JSONObject().put("ok", true))
            } catch (e: Exception) {
                if (run == loginRun) emit("login", JSONObject().put("ok", false).put("err", e.message ?: "erreur"))
            }
        }.start()
    }

    private fun save(tok: JSONObject, client: String, issuer: String, oldRefresh: String): JSONObject {
        val o = JSONObject().put("access", tok.getString("access_token")).put("refresh", tok.optString("refresh_token").ifEmpty { oldRefresh })
            .put("exp", System.currentTimeMillis() + tok.optLong("expires_in", 3600L) * 1000L).put("client", client).put("issuer", issuer)
        file.writeText(o.toString()); return o
    }

    private fun token(): JSONObject {
        val t = load() ?: throw Exception("non connecté")
        if (System.currentTimeMillis() < t.getLong("exp") - 60000L) return t
        val r = http("POST", t.getString("issuer") + "/oauth2/token", form("grant_type" to "refresh_token", "client_id" to t.getString("client"), "refresh_token" to t.getString("refresh")), "application/x-www-form-urlencoded")
        if (r.code == 400 || r.code == 401) { file.delete(); throw Exception("connexion COROS expirée, reconnectez-vous") }
        return save(need("Renouvellement", r, 200), t.getString("client"), t.getString("issuer"), t.getString("refresh"))
    }

    private fun rpc(t: JSONObject, id: Int, method: String, params: JSONObject): JSONObject {
        val r = http("POST", t.getString("issuer") + "/mcp", JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params).toString(), "application/json",
            mapOf("Authorization" to "Bearer " + t.getString("access"), "Accept" to "application/json, text/event-stream"))
        val p = need("Demande COROS", r, 200)
        p.optJSONObject("error")?.let { throw Exception("COROS : " + it.optString("message").take(300)) }
        return p.optJSONObject("result") ?: throw Exception("réponse COROS vide")
    }
    private fun init(): JSONObject {
        val t = token()
        rpc(t, 1, "initialize", JSONObject().put("protocolVersion", "2025-06-18").put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", appName).put("version", "1.0")))
        return t
    }

    /** Appelle un outil COROS ; jamais relancé tout seul (une création pourrait être faite deux fois). */
    @JavascriptInterface
    fun call(id: String, tool: String, args: String) {
        exec.execute {
            val o = JSONObject().put("id", id)
            try {
                val res = rpc(init(), 2, "tools/call", JSONObject().put("name", tool).put("arguments", JSONObject(args)))
                o.put("ok", !res.optBoolean("isError")).put("res", res)
            } catch (e: Exception) { o.put("ok", false).put("err", e.message ?: "erreur") }
            emit("call", o)
        }
    }

    /** Description des outils proposés par COROS. */
    @JavascriptInterface
    fun tools(id: String) {
        exec.execute {
            val o = JSONObject().put("id", id)
            try {
                val t = init(); val all = JSONArray(); var cur = ""; var n = 2
                do {
                    val r = rpc(t, n++, "tools/list", if (cur.isEmpty()) JSONObject() else JSONObject().put("cursor", cur))
                    val a = r.optJSONArray("tools") ?: JSONArray()
                    for (i in 0 until a.length()) all.put(a.get(i))
                    cur = if (r.isNull("nextCursor")) "" else r.optString("nextCursor")
                } while (cur.isNotEmpty() && n < 30)
                o.put("ok", true).put("tools", all)
            } catch (e: Exception) { o.put("ok", false).put("err", e.message ?: "erreur") }
            emit("tools", o)
        }
    }
}
