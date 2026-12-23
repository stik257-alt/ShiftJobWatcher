package ru.shiftjob.watcher

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.Html
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class Vacancy(
    val id: String,
    val source: String,
    val title: String,
    val salaryText: String,
    val employer: String,
    val metro: String,
    val url: String,
    val publishedAt: String,
)

interface VacancySource {
    fun fetch(): List<Vacancy>
}

private val SHIFT_1_3_RE = Regex(
    """(сутк\w*\s*(/|через)\s*тр\w*|1\s*/\s*3|суточн\w*\s+график|ONE_ON_THREE_OFF)""",
    RegexOption.IGNORE_CASE,
)

class HhSource(
    private val client: OkHttpClient,
    private val contactEmail: String,
) : VacancySource {

    private val stateRe = Regex(
        """<template[^>]*id="HH-Lux-InitialState"[^>]*>(.*?)</template>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    override fun fetch(): List<Vacancy> {
        val searchEndpoint = "https://" + "hh.ru/search/vacancy"
        val url = searchEndpoint.toHttpUrl().newBuilder()
            .addQueryParameter(
                "text",
                "дежурный техник OR инженер по эксплуатации OR техник по эксплуатации",
            )
            .addQueryParameter("area", "1")
            .addQueryParameter("work_schedule_by_days", "ONE_ON_THREE_OFF")
            .addQueryParameter("salary", "100000")
            .addQueryParameter("currency_code", "RUR")
            .addQueryParameter("only_with_salary", "true")
            .addQueryParameter("order_by", "publication_time")
            .build()

        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            )
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ru-RU,ru;q=0.9")
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                error("hh.ru вернул код ${response.code}: ${body.take(120)}")
            }
            val rawTemplate = stateRe.find(body)?.groupValues?.get(1)
                ?: error("hh.ru не вернул блок вакансий (длина ответа ${body.length})")

            val decoded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Html.fromHtml(rawTemplate, Html.FROM_HTML_MODE_LEGACY).toString()
            } else {
                @Suppress("DEPRECATION")
                Html.fromHtml(rawTemplate).toString()
            }

            val root = JSONObject(decoded)
            val searchResult = root.optJSONObject("vacancySearchResult")
            val items = searchResult?.optJSONArray("vacancies")
                ?: error("Нет vacancySearchResult.vacancies; ключи: ${root.keys().asSequence().take(8).joinToString()}")

            val result = mutableListOf<Vacancy>()
            for (i in 0 until items.length()) {
                val obj = items.getJSONObject(i)
                val comp = obj.optJSONObject("compensation")
                val from = comp?.optString("from")?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                val to = comp?.optString("to")?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                if ((from > 0 || to > 0) && maxOf(from, to) < 100_000) continue

                val grossSuffix = if (comp?.optBoolean("gross", false) == true) " до вычета" else " на руки"
                val salaryLabel = if (from > 0 || to > 0) {
                    buildString {
                        if (from > 0) append("от ").append(formatRub(from)).append(' ')
                        if (to > 0) append("до ").append(formatRub(to)).append(' ')
                        append('₽').append(grossSuffix)
                    }.trim()
                } else {
                    "от 100 000 ₽"
                }

                val metro = obj.optJSONObject("metroStation")?.optString("name").orEmpty()
                    .ifBlank {
                        obj.optJSONArray("metroStations")
                            ?.optJSONObject(0)
                            ?.optString("name")
                            .orEmpty()
                    }
                val published = obj.optString("publicationTime").take(10)
                val id = obj.optString("vacancyId").ifBlank { i.toString() }
                val link = obj.optJSONObject("links")?.optString("desktop").orEmpty()
                    .ifBlank { "https://" + "hh.ru/vacancy/$id" }

                result += Vacancy(
                    id = "hh_$id",
                    source = "hh.ru",
                    title = obj.optString("name"),
                    salaryText = salaryLabel,
                    employer = obj.optJSONObject("company")?.optString("name").orEmpty(),
                    metro = metro,
                    url = link,
                    publishedAt = published,
                )
            }
            return result.sortedByDescending { v ->
                SHIFT_1_3_RE.containsMatchIn("${v.title} ${v.employer}")
            }
        }
    }
}

private fun formatRub(value: Int): String =
    value.toString().reversed().chunked(3).joinToString(" ").reversed()

object VacancyStore {
    private const val PREFS = "shift_vacancies_store"
    private const val KEY_ITEMS = "items_json"
    private const val KEY_SEEN = "seen_ids"

    fun load(context: Context): List<Vacancy> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, "[]")
            .orEmpty()
        val arr = JSONArray(raw)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Vacancy(
                id = o.getString("id"),
                source = o.optString("source"),
                title = o.optString("title"),
                salaryText = o.optString("salaryText"),
                employer = o.optString("employer"),
                metro = o.optString("metro"),
                url = o.optString("url"),
                publishedAt = o.optString("publishedAt"),
            )
        }
    }

    fun mergeAndFindNew(context: Context, fetched: List<Vacancy>): Pair<List<Vacancy>, List<Vacancy>> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getStringSet(KEY_SEEN, emptySet())?.toMutableSet() ?: mutableSetOf()
        val existing = load(context)

        val fresh = fetched.filter { seen.add(it.id) }
        val merged = (fetched + existing).distinctBy { it.id }.take(150)

        val arr = JSONArray()
        merged.forEach { v ->
            arr.put(
                JSONObject()
                    .put("id", v.id)
                    .put("source", v.source)
                    .put("title", v.title)
                    .put("salaryText", v.salaryText)
                    .put("employer", v.employer)
                    .put("metro", v.metro)
                    .put("url", v.url)
                    .put("publishedAt", v.publishedAt),
            )
        }

        prefs.edit()
            .putString(KEY_ITEMS, arr.toString())
            .putStringSet(KEY_SEEN, seen.toList().takeLast(600).toSet())
            .apply()

        return merged to fresh
    }
}

object VacancySync {
    private const val CONTACT_EMAIL = "your-email@example.com"

    suspend fun runOnce(context: Context, sendNotifications: Boolean): Pair<List<Vacancy>, List<Vacancy>> =
        withContext(Dispatchers.IO) {
            val client = OkHttpClient.Builder()
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
            val sources: List<VacancySource> = listOf(
                HhSource(client, CONTACT_EMAIL),
            )
            val collected = sources.flatMap { it.fetch() }
            val result = VacancyStore.mergeAndFindNew(context, collected)
            if (sendNotifications) {
                result.second.take(5).forEach { notifyVacancy(context, it) }
            }
            result
        }

    private fun notifyVacancy(context: Context, item: Vacancy) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "shift_1_3_vacancies"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "Вакансии сутки/трое",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }

        val openIntent = PendingIntent.getActivity(
            context,
            item.id.hashCode(),
Intent(Intent.ACTION_VIEW, Uri.parse(item.url)),
PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
)
val metroPart = if (item.metro.isNotBlank()) " · м. ${item.metro}" else ""
val notification = NotificationCompat.Builder(context, channelId)
.setSmallIcon(android.R.drawable.ic_dialog_info)
.setContentTitle("${item.title} — ${item.salaryText}")
.setContentText("${item.employer}$metroPart (${item.source})")
.setContentIntent(openIntent)
.setAutoCancel(true)
.build()
manager.notify(item.id.hashCode(), notification)
}
}
class VacancyWorker(
context: Context,
params: WorkerParameters,
) : CoroutineWorker(context, params) {
override suspend fun doWork(): Result =
runCatching {
VacancySync.runOnce(applicationContext, sendNotifications = true)
Result.success()
}.getOrElse {
Result.retry()
}
}
fun scheduleHourlyWatcher(context: Context) {
val constraints = Constraints.Builder()
.setRequiredNetworkType(NetworkType.CONNECTED)
.build()
val work = PeriodicWorkRequest.Builder(
VacancyWorker::class.java,
1,
TimeUnit.HOURS,
)
.setConstraints(constraints)
.build()
WorkManager.getInstance(context).enqueueUniquePeriodicWork(
"shift_job_hourly_watcher",
ExistingPeriodicWorkPolicy.KEEP,
work,
)
}
