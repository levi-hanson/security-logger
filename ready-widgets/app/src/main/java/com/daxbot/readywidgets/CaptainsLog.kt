package com.daxbot.readywidgets

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlin.concurrent.thread

/**
 * The captain's log: voice or typed entries, kept on the phone until they reach the Google
 * Sheet's web app (see ready-widgets/captains-log/Code.gs). Entries wait in a queue, so one
 * recorded with no signal is sent later by [LogSyncJob]. Each entry carries an id, and the
 * sheet skips an id it already has, so a resend after an unclear failure never doubles a row.
 */
object CaptainsLog {
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val lock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences("captains_log", Context.MODE_PRIVATE)

    /** The sheet's web app URL (ends in /exec). Anyone with it can add rows, so it stays on the phone. */
    fun endpoint(context: Context): String? = prefs(context).getString("endpoint", null)

    fun setEndpoint(context: Context, url: String?) {
        prefs(context).edit().putString("endpoint", url?.trim()?.takeIf { it.isNotEmpty() }).apply()
    }

    fun lastError(context: Context): String? = prefs(context).getString("error", null)

    private fun pending(context: Context): JSONArray =
        try { JSONArray(prefs(context).getString("pending", "[]")) } catch (e: Exception) { JSONArray() }

    fun pendingCount(context: Context): Int = synchronized(lock) { pending(context).length() }

    /** Saves an entry on the phone and starts sending it. */
    fun add(context: Context, text: String, source: String) {
        val entry = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("at", Instant.now().toString())
            .put("text", text)
            .put("source", source)
        synchronized(lock) {
            val queue = pending(context).put(entry)
            prefs(context).edit().putString("pending", queue.toString()).apply()
        }
        LogSyncJob.schedule(context)
    }

    /** The sheet refused an entry for what it holds, so sending it again as-is can't help. */
    class RefusedException(message: String) : IOException(message)

    /** Longest piece sent in one row; a longer entry goes as "part 1 of N" rows (older copies of the sheet script refuse over 20,000). */
    private const val MAX_PART = 15_000

    private fun refused(context: Context): JSONArray =
        try { JSONArray(prefs(context).getString("refused", "[]")) } catch (e: Exception) { JSONArray() }

    fun refusedCount(context: Context): Int = synchronized(lock) { refused(context).length() }

    fun refusedReason(context: Context): String? = prefs(context).getString("refused_reason", null)

    /** Every entry still on the phone (waiting, then refused), oldest first, for review. */
    fun entriesOnPhone(context: Context): List<JSONObject> = synchronized(lock) {
        val all = ArrayList<JSONObject>()
        for (list in listOf(pending(context), refused(context))) {
            for (i in 0 until list.length()) all.add(list.getJSONObject(i))
        }
        all
    }

    /** Throws away the entries with these ids, wherever they wait. */
    fun discard(context: Context, ids: Set<String>) {
        synchronized(lock) {
            fun without(list: JSONArray): String {
                val rest = JSONArray()
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    if (item.optString("id") !in ids) rest.put(item)
                }
                return rest.toString()
            }
            prefs(context).edit()
                .putString("pending", without(pending(context)))
                .putString("refused", without(refused(context)))
                .apply()
        }
    }

    /** Puts refused entries back in the queue, for after the sheet's script is fixed. */
    fun retryRefused(context: Context) {
        synchronized(lock) {
            val queue = pending(context)
            val back = refused(context)
            for (i in 0 until back.length()) queue.put(back.getJSONObject(i))
            prefs(context).edit().putString("pending", queue.toString()).putString("refused", "[]")
                .remove("refused_reason").apply()
        }
        LogSyncJob.schedule(context)
    }

    /**
     * Sends waiting entries, oldest first. Stops at a send that fails (no connection, the sheet
     * unreachable), so they keep their order; an entry the sheet refuses is set aside instead, so
     * it can't hold up the ones after it. Blocks. Returns how many were sent.
     */
    fun flush(context: Context): Int {
        val url = endpoint(context) ?: throw IOException("Add your sheet's web app address in the Ready Widgets app.")
        var sent = 0
        while (true) {
            val entry = synchronized(lock) { splitFirstIfLong(context) } ?: break
            try {
                post(url, entry)
                synchronized(lock) { removeFromQueue(context, entry, keep = false) }
                sent++
            } catch (e: RefusedException) {
                synchronized(lock) { removeFromQueue(context, entry, keep = true) }
                prefs(context).edit().putString("refused_reason", e.message).apply()
            } catch (e: IOException) {
                prefs(context).edit().putString("error", e.message ?: e.javaClass.simpleName).apply()
                throw e
            }
        }
        prefs(context).edit().remove("error").apply()
        return sent
    }

    /** Returns the first waiting entry, first splitting it into parts in the queue if it's too long for one row. */
    private fun splitFirstIfLong(context: Context): JSONObject? {
        val queue = pending(context)
        val first = queue.optJSONObject(0) ?: return null
        val text = first.optString("text")
        if (text.length <= MAX_PART) return first
        val pieces = ArrayList<String>()
        var rest = text.trim()
        // Leave room for the "(part 1 of N) " label, so a labelled part doesn't get split again.
        val room = MAX_PART - 40
        while (rest.length > room) {
            var cut = rest.lastIndexOf(' ', room)
            if (cut < room / 2) cut = room
            pieces.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) pieces.add(rest)
        val rebuilt = JSONArray()
        pieces.forEachIndexed { i, piece ->
            rebuilt.put(
                JSONObject(first.toString())
                    .put("id", first.optString("id") + "-p" + (i + 1))
                    .put("text", "(part ${i + 1} of ${pieces.size}) $piece"),
            )
        }
        for (i in 1 until queue.length()) rebuilt.put(queue.getJSONObject(i))
        prefs(context).edit().putString("pending", rebuilt.toString()).apply()
        return rebuilt.getJSONObject(0)
    }

    private fun removeFromQueue(context: Context, entry: JSONObject, keep: Boolean) {
        val queue = pending(context)
        val rest = JSONArray()
        for (i in 0 until queue.length()) {
            val item = queue.getJSONObject(i)
            if (item.optString("id") != entry.optString("id")) rest.put(item)
        }
        val edit = prefs(context).edit().putString("pending", rest.toString())
        if (keep) edit.putString("refused", refused(context).put(entry).toString())
        edit.apply()
    }

    private fun post(url: String, entry: JSONObject) {
        val request = Request.Builder().url(url).post(entry.toString().toRequestBody(JSON)).build()
        // Apps Script answers a POST with a redirect to its result, which OkHttp follows.
        Ready.http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (response.code == 401 || response.code == 403) {
                throw IOException(
                    "The sheet asked for a Google sign-in (${response.code}). Use the deployment's /exec address " +
                        "(not /dev), with \"Who has access\" set to \"Anyone\".",
                )
            }
            if (!response.isSuccessful) throw IOException("The sheet answered ${response.code}")
            val json = try { JSONObject(body) } catch (e: Exception) {
                throw IOException("The sheet didn't answer as expected. Deploy its web app with access set to \"Anyone\".")
            }
            if (!json.optBoolean("ok")) throw RefusedException("The sheet refused an entry: ${json.optString("error", "unknown reason")}")
        }
    }

    /** For the settings screen: send now, off the main thread. */
    fun flushInBackground(context: Context, done: (String) -> Unit) {
        thread {
            val message = try {
                val sent = flush(context)
                if (sent == 0) "Nothing waiting to send." else "Sent $sent ${if (sent == 1) "entry" else "entries"}."
            } catch (e: Exception) {
                "Couldn't send: ${e.message ?: e.javaClass.simpleName}"
            }
            done(message)
        }
    }
}

/** Sends waiting log entries once the phone has a connection; Android retries it if a send fails. */
class LogSyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            val retry = try {
                CaptainsLog.flush(applicationContext)
                false
            } catch (e: Exception) {
                CaptainsLog.endpoint(applicationContext) != null
            }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        private const val JOB_ID = 3

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, LogSyncJob::class.java)
            val expedited = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExpedited(true)
                .build()
            if (scheduler.schedule(expedited) != JobScheduler.RESULT_SUCCESS) {
                scheduler.schedule(
                    JobInfo.Builder(JOB_ID, component)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                        .build(),
                )
            }
        }
    }
}
