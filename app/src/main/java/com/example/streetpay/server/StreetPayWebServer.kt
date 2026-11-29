package com.example.streetpay.server

import android.content.Context
import android.util.Log
import com.example.streetpay.data.AppDatabase
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.security.AdminPinStore
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * LAN web dashboard for Server mode, built on NanoHTTPD.
 *
 * Routes
 *   GET  /                  dashboard page (redirects to /login without a session)
 *   GET  /app.js            dashboard script
 *   GET  /login             login page
 *   POST /login             form field "pin" = dashboard PIN; sets an HttpOnly session cookie
 *   POST /logout            ends the session
 *   GET  /api/transactions  JSON, optional ?date=yyyy-MM-dd&network=MTN|Telecel|AirtelTigo
 *   GET  /api/status        JSON
 * Everything except /login requires a valid session (API answers 401). Other methods get 405.
 */
class StreetPayWebServer(
    context: Context,
    val port: Int
) : NanoHTTPD(port) {

    private val appContext = context.applicationContext
    private val dao = AppDatabase.getDatabase(appContext).transactionDao()

    fun startServer() {
        start(SOCKET_READ_TIMEOUT, false)
        Log.d(TAG, "Server started on port $port")
    }

    fun stopServer() {
        stop()
        Log.d(TAG, "Server stopped")
    }

    override fun serve(session: IHTTPSession): Response {
        return try {
            route(session)
        } catch (e: Exception) {
            Log.e(TAG, "Request failed: ${session.uri}", e)
            text(Response.Status.INTERNAL_ERROR, "text/plain", "Internal error")
        }.also { secureHeaders(it) }
    }

    private fun route(session: IHTTPSession): Response {
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        val method = session.method
        val clientIp = session.headers["remote-addr"] ?: "unknown"

        when (uri) {
            "/login" -> return when (method) {
                Method.GET -> html(LOGIN_HTML.replace("{{MESSAGE}}", loginMessage(session)))
                Method.POST -> handleLogin(session, clientIp)
                else -> methodNotAllowed("GET, POST")
            }
            "/logout" -> {
                if (method != Method.POST) return methodNotAllowed("POST")
                sessionToken(session)?.let { DashboardSessions.revoke(it) }
                return redirect("/login").also {
                    it.addHeader("Set-Cookie", "$COOKIE_NAME=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
                }
            }
        }

        if (method != Method.GET) return methodNotAllowed("GET")

        val authed = sessionToken(session)?.let { DashboardSessions.isValid(it) } == true
        val isApi = uri.startsWith("/api/")

        if (!authed) {
            return if (isApi) {
                json(Response.Status.UNAUTHORIZED, JSONObject().put("error", "unauthorized").toString())
            } else if (uri == "/") {
                redirect("/login")
            } else {
                text(Response.Status.UNAUTHORIZED, "text/plain", "Unauthorized")
            }
        }

        return when (uri) {
            "/" -> html(DASHBOARD_HTML)
            "/app.js" -> text(Response.Status.OK, "application/javascript; charset=utf-8", DASHBOARD_JS)
            "/api/transactions" -> handleTransactions(session)
            "/api/status" -> json(
                Response.Status.OK,
                JSONObject()
                    .put("status", "running")
                    .put("app", "TransPay")
                    .put("mode", "SERVER")
                    .put("port", port)
                    .put("url", NetworkUtils.dashboardUrl(appContext, port))
                    .toString()
            )
            else -> text(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }
    }

    private fun handleLogin(session: IHTTPSession, clientIp: String): Response {
        if (!AdminPinStore.hasPin(appContext, AdminPinStore.Kind.DASHBOARD)) {
            return redirect("/login?e=nopin")
        }
        if (LoginThrottle.isLocked(clientIp)) {
            return redirect("/login?e=locked")
        }

        val body = HashMap<String, String>()
        session.parseBody(body)
        val pin = session.parameters["pin"]?.firstOrNull().orEmpty()

        return if (AdminPinStore.isValidFormat(pin) &&
            AdminPinStore.verify(appContext, AdminPinStore.Kind.DASHBOARD, pin)
        ) {
            LoginThrottle.recordSuccess(clientIp)
            val token = DashboardSessions.create()
            redirect("/").also {
                it.addHeader(
                    "Set-Cookie",
                    "$COOKIE_NAME=$token; Path=/; Max-Age=${DashboardSessions.TTL_SECONDS}; HttpOnly; SameSite=Strict"
                )
            }
        } else {
            LoginThrottle.recordFailure(clientIp)
            redirect(if (LoginThrottle.isLocked(clientIp)) "/login?e=locked" else "/login?e=bad")
        }
    }

    private fun handleTransactions(session: IHTTPSession): Response {
        val dateParam = session.parameters["date"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        val networkParam = session.parameters["network"]?.firstOrNull()?.takeIf { it.isNotBlank() }

        val transactions: List<TransactionEntity> = runBlocking {
            if (dateParam != null) {
                val range = dayRange(dateParam)
                    ?: return@runBlocking null
                dao.getByDateRangeOnce(range.first, range.second)
            } else {
                dao.getAllOnce()
            }
        } ?: return json(
            Response.Status.BAD_REQUEST,
            JSONObject().put("error", "date must be yyyy-MM-dd").toString()
        )

        val filtered = if (networkParam != null) {
            transactions.filter { it.network.equals(networkParam, ignoreCase = true) }
        } else transactions

        val array = JSONArray()
        filtered.forEach { tx ->
            array.put(
                JSONObject()
                    .put("id", tx.id)
                    .put("transactionId", tx.transactionId)
                    .put("name", tx.name)
                    .put("amount", tx.amount)
                    .put("transactionType", tx.transactionType)
                    .put("reference", tx.reference ?: JSONObject.NULL)
                    .put("timestamp", tx.timestamp)
                    .put("network", tx.network)
                    .put("balance", tx.balance ?: JSONObject.NULL)
                    .put("isSeen", tx.isSeen)
                    .put("suspicious", tx.suspicious)
            )
        }
        return json(Response.Status.OK, array.toString())
    }

    private fun dayRange(date: String): Pair<Long, Long>? {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
        val parsed = runCatching { format.parse(date) }.getOrNull() ?: return null
        val cal = Calendar.getInstance().apply { time = parsed }
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, 1)
        return start to cal.timeInMillis - 1
    }

    private fun loginMessage(session: IHTTPSession): String =
        when (session.parameters["e"]?.firstOrNull()) {
            "bad" -> "<p class=\"err\">Wrong PIN. Try again.</p>"
            "locked" -> "<p class=\"err\">Too many attempts. Wait a few minutes and try again.</p>"
            "nopin" -> "<p class=\"err\">No dashboard PIN is set. Set one in TransPay &gt; Settings on the phone.</p>"
            else -> ""
        }

    private fun sessionToken(session: IHTTPSession): String? =
        session.cookies.read(COOKIE_NAME)?.takeIf { it.isNotBlank() }

    // ---- response helpers ----

    private fun text(status: Response.IStatus, mime: String, body: String): Response =
        newFixedLengthResponse(status, mime, body)

    private fun html(body: String) = text(Response.Status.OK, "text/html; charset=utf-8", body)

    private fun json(status: Response.IStatus, body: String) =
        text(status, "application/json; charset=utf-8", body)

    private fun redirect(location: String): Response =
        text(Response.Status.REDIRECT_SEE_OTHER, "text/plain", "").also { it.addHeader("Location", location) }

    private fun methodNotAllowed(allow: String): Response =
        text(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "Method not allowed").also {
            it.addHeader("Allow", allow)
        }

    private fun secureHeaders(response: Response) {
        response.addHeader("Cache-Control", "no-store")
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader("X-Frame-Options", "DENY")
        response.addHeader("Referrer-Policy", "no-referrer")
        response.addHeader(
            "Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; form-action 'self'"
        )
    }

    companion object {
        private const val TAG = "StreetPayWebServer"
        private const val COOKIE_NAME = "sp_session"

        private val LOGIN_HTML = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>TransPay Dashboard - Sign in</title>
              <style>
                * { box-sizing: border-box; font-family: system-ui, -apple-system, sans-serif; }
                body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center; background: #0f172a; color: #f8fafc; }
                form { background: #1e293b; border: 1px solid #334155; border-radius: 12px; padding: 28px; width: 100%; max-width: 340px; }
                h1 { font-size: 1.25rem; margin: 0 0 4px; }
                p { color: #94a3b8; font-size: 0.9rem; margin: 0 0 18px; }
                .err { color: #f87171; }
                input { width: 100%; padding: 12px; font-size: 1.2rem; letter-spacing: 0.3em; border-radius: 8px; border: 1px solid #334155; background: #0f172a; color: #fff; margin-bottom: 14px; }
                button { width: 100%; padding: 12px; border: 0; border-radius: 8px; background: #006437; color: #fff; font-weight: 600; font-size: 1rem; cursor: pointer; }
              </style>
            </head>
            <body>
              <form method="post" action="/login" autocomplete="off">
                <h1>TransPay Dashboard</h1>
                <p>Enter the dashboard PIN set on the TransPay phone.</p>
                {{MESSAGE}}
                <input type="password" name="pin" inputmode="numeric" pattern="[0-9]*" minlength="4" maxlength="8" required autofocus>
                <button type="submit">Sign in</button>
              </form>
            </body>
            </html>
        """.trimIndent()

        private val DASHBOARD_HTML = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>TransPay Server Dashboard</title>
              <style>
                :root { --primary: #006437; --bg: #0f172a; --card: #1e293b; --text: #f8fafc; --muted: #94a3b8; --border: #334155; }
                * { box-sizing: border-box; margin: 0; padding: 0; font-family: system-ui, -apple-system, sans-serif; }
                body { background: var(--bg); color: var(--text); padding: 20px; line-height: 1.5; }
                .container { max-width: 1100px; margin: 0 auto; }
                header { display: flex; flex-wrap: wrap; gap: 12px; justify-content: space-between; align-items: center; padding-bottom: 20px; border-bottom: 1px solid var(--border); margin-bottom: 24px; }
                .logo { display: flex; align-items: center; gap: 12px; }
                .badge { background: var(--primary); color: #fff; padding: 6px 12px; border-radius: 8px; font-weight: bold; }
                .status { color: #10b981; border: 1px solid #10b981; padding: 6px 14px; border-radius: 20px; font-size: 0.875rem; font-weight: 600; }
                .status.down { color: #f87171; border-color: #f87171; }
                .controls { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; margin-bottom: 20px; }
                .controls label { color: var(--muted); font-size: 0.85rem; }
                .controls input, .controls select, .controls button { background: var(--card); color: var(--text); border: 1px solid var(--border); border-radius: 8px; padding: 8px 10px; }
                .controls button { cursor: pointer; }
                .stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 16px; margin-bottom: 24px; }
                .stat { background: var(--card); border: 1px solid var(--border); padding: 18px; border-radius: 12px; }
                .stat-label { color: var(--muted); font-size: 0.85rem; }
                .stat-val { font-size: 1.6rem; font-weight: 700; font-variant-numeric: tabular-nums; }
                .card { background: var(--card); border: 1px solid var(--border); border-radius: 12px; overflow-x: auto; }
                .card-header { padding: 14px 20px; border-bottom: 1px solid var(--border); display: flex; justify-content: space-between; font-weight: 600; }
                .muted { color: var(--muted); font-size: 0.8rem; font-weight: 400; }
                table { width: 100%; border-collapse: collapse; text-align: left; }
                th { color: var(--muted); font-size: 0.75rem; text-transform: uppercase; letter-spacing: 0.05em; padding: 10px 20px; border-bottom: 1px solid var(--border); }
                td { padding: 12px 20px; border-bottom: 1px solid var(--border); font-size: 0.95rem; }
                tr:last-child td { border-bottom: none; }
                .net { padding: 3px 9px; border-radius: 6px; font-size: 0.8rem; font-weight: 700; display: inline-block; }
                .net-mtn { background: #ffcc00; color: #000; }
                .net-telecel { background: #e11d48; color: #fff; }
                .net-airteltigo { background: #2563eb; color: #fff; }
                .net-unknown { background: var(--border); color: #fff; }
                .amount { font-weight: 700; color: #34d399; font-variant-numeric: tabular-nums; }
                .amount-out { color: #f87171; }
                .mono { font-family: ui-monospace, monospace; font-size: 0.85rem; }
                .empty { text-align: center; color: var(--muted); }
                .suspicious { color: #f87171; font-size: 0.8rem; font-weight: 700; }
              </style>
            </head>
            <body>
              <div class="container">
                <header>
                  <div class="logo"><div class="badge">TransPay</div><h2>Server Dashboard</h2></div>
                  <div style="display:flex;gap:10px;align-items:center">
                    <div class="status" id="status">Connecting...</div>
                    <form method="post" action="/logout"><button type="submit" style="background:none;border:1px solid #334155;color:#94a3b8;border-radius:8px;padding:6px 12px;cursor:pointer">Sign out</button></form>
                  </div>
                </header>
                <div class="controls">
                  <label for="date">Date</label><input type="date" id="date">
                  <label for="network">Network</label>
                  <select id="network">
                    <option value="">All</option>
                    <option value="MTN">MTN</option>
                    <option value="Telecel">Telecel</option>
                    <option value="AirtelTigo">AirtelTigo</option>
                  </select>
                  <button type="button" id="all-dates">All dates</button>
                </div>
                <div class="stats">
                  <div class="stat"><div class="stat-label">Transactions</div><div class="stat-val" id="total-count">0</div></div>
                  <div class="stat"><div class="stat-label">Total received</div><div class="stat-val" id="total-revenue">GHS 0.00</div></div>
                </div>
                <div class="card">
                  <div class="card-header"><span>Transactions</span><span class="muted" id="last-updated">Refreshes every 3 s</span></div>
                  <table>
                    <thead><tr><th>Date &amp; time</th><th>Network</th><th>From</th><th>Amount</th><th>Reference</th><th>Transaction ID</th></tr></thead>
                    <tbody id="tx-rows"><tr><td colspan="6" class="empty">Loading...</td></tr></tbody>
                  </table>
                </div>
              </div>
              <script src="/app.js"></script>
            </body>
            </html>
        """.trimIndent()

        // No Kotlin string templates below: the script deliberately avoids the dollar sign.
        // All transaction data is inserted with textContent, never innerHTML.
        private val DASHBOARD_JS = """
            (function () {
              var dateInput = document.getElementById('date');
              var networkSelect = document.getElementById('network');
              var tbody = document.getElementById('tx-rows');
              var statusEl = document.getElementById('status');
              var KNOWN = { mtn: 1, telecel: 1, airteltigo: 1 };

              function pad(n) { return n < 10 ? '0' + n : '' + n; }
              var now = new Date();
              dateInput.value = now.getFullYear() + '-' + pad(now.getMonth() + 1) + '-' + pad(now.getDate());

              function cell(text, cls) {
                var td = document.createElement('td');
                if (cls) td.className = cls;
                td.textContent = text;
                return td;
              }

              function messageRow(text) {
                var tr = document.createElement('tr');
                var td = cell(text, 'empty');
                td.colSpan = 6;
                tr.appendChild(td);
                return tr;
              }

              function render(list) {
                var total = 0;
                var frag = document.createDocumentFragment();
                if (list.length === 0) {
                  frag.appendChild(messageRow('No transactions for this filter.'));
                }
                list.forEach(function (tx) {
                  var amount = typeof tx.amount === 'number' ? tx.amount : 0;
                  var out = tx.transactionType === 'CASH_OUT';
                  if (!tx.suspicious && !out) total += amount;
                  var tr = document.createElement('tr');
                  tr.appendChild(cell(new Date(tx.timestamp).toLocaleString()));
                  var netTd = document.createElement('td');
                  var badge = document.createElement('span');
                  var key = String(tx.network || '').toLowerCase();
                  badge.className = 'net ' + (KNOWN[key] ? 'net-' + key : 'net-unknown');
                  badge.textContent = tx.network || 'Unknown';
                  netTd.appendChild(badge);
                  tr.appendChild(netTd);
                  var nameTd = document.createElement('td');
                  var strong = document.createElement('strong');
                  strong.textContent = tx.name || 'Unknown';
                  nameTd.appendChild(strong);
                  if (tx.suspicious) {
                    var warn = document.createElement('span');
                    warn.className = 'suspicious';
                    warn.textContent = 'Suspicious: not from MoMo';
                    nameTd.appendChild(document.createElement('br'));
                    nameTd.appendChild(warn);
                  }
                  tr.appendChild(nameTd);
                  tr.appendChild(cell((out ? 'GHS -' : 'GHS ') + amount.toFixed(2), out ? 'amount amount-out' : 'amount'));
                  tr.appendChild(cell(tx.reference || '-'));
                  tr.appendChild(cell(tx.transactionId || '-', 'mono'));
                  frag.appendChild(tr);
                });
                tbody.replaceChildren(frag);
                document.getElementById('total-count').textContent = String(list.length);
                document.getElementById('total-revenue').textContent = 'GHS ' + total.toFixed(2);
                document.getElementById('last-updated').textContent = 'Updated ' + new Date().toLocaleTimeString();
              }

              function load() {
                var params = new URLSearchParams();
                if (dateInput.value) params.set('date', dateInput.value);
                if (networkSelect.value) params.set('network', networkSelect.value);
                fetch('/api/transactions?' + params.toString(), { credentials: 'same-origin' })
                  .then(function (res) {
                    if (res.status === 401) { window.location.href = '/login'; throw new Error('unauthorized'); }
                    if (!res.ok) throw new Error('HTTP ' + res.status);
                    return res.json();
                  })
                  .then(function (list) {
                    statusEl.textContent = 'Server live';
                    statusEl.className = 'status';
                    render(list);
                  })
                  .catch(function () {
                    statusEl.textContent = 'Connection lost';
                    statusEl.className = 'status down';
                  });
              }

              dateInput.addEventListener('change', load);
              networkSelect.addEventListener('change', load);
              document.getElementById('all-dates').addEventListener('click', function () { dateInput.value = ''; load(); });
              load();
              setInterval(load, 3000);
            })();
        """.trimIndent()
    }
}
