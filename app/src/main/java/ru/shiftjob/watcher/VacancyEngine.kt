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
                """("дежурный техник" OR "инженер по эксплуатации" OR "техник по эксплуатации") AND ("сутки" OR "1/3")""",
            )
            .addQueryParameter("area", "1")
            .addQueryParameter("salary", "100000")
            .addQueryParameter("currency_code", "RUR")
            .addQueryParameter("only_with_salary", "true")
            .addQueryParameter("order_by", "publication_time")
            .build()

        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36",
            )
            .header("Accept-Language", "ru-RU,ru;q=0.9")
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                error("hh.ru вернул код ${response.code}: ${body.take(120)}")
            }
            val rawTemplate = stateRe.find(body)?.groupValues?.get(1)
                ?: error("hh.ru не вернул блок вакансий (возможно, капча)")

            val decoded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                android.text.Html.fromHtml(rawTemplate, android.text.Html.FROM_HTML_MODE_LEGACY).toString()
            } else {
                @Suppress("DEPRECATION")
                android.text.Html.fromHtml(rawTemplate).toString()
            }

            val items = JSONObject(decoded)
                .optJSONObject("vacancySearchResult")
                ?.optJSONArray("vacancies")
                ?: return emptyList()

            val result = mutableListOf<Vacancy>()
            for (i in 0 until items.length()) {
                val obj = items.getJSONObject(i)
                val comp = obj.optJSONObject("compensation") ?: continue
                val from = comp.optInt("from", 0)
                val to = comp.optInt("to", 0)
                if (maxOf(from, to) < 100_000) continue

                val title = obj.optString("name")
                val snippet = obj.optJSONObject("snippet")
                val textBlob = buildString {
                    append(title).append(' ')
                    append(snippet?.optString("req").orEmpty()).append(' ')
                    append(snippet?.optString("resp").orEmpty())
                }
                if (!SHIFT_1_3_RE.containsMatchIn(textBlob)) continue

                val grossSuffix = if (comp.optBoolean("gross", false)) " до вычета" else " на руки"
                val salaryLabel = buildString {
                    if (from > 0) append("от ").append(formatRub(from)).append(' ')
                    if (to > 0) append("до ").append(formatRub(to)).append(' ')
                    append('₽').append(grossSuffix)
                }.trim()

                val metro = obj.optJSONObject("metroStation")?.optString("name").orEmpty()
                val published = obj.optString("publicationTime").take(10)
                val id = obj.optString("vacancyId")
                val link = obj.optJSONObject("links")?.optString("desktop").orEmpty()
                    .ifBlank { "https://" + "hh.ru/vacancy/$id" }

                result += Vacancy(
                    id = "hh_$id",
                    source = "hh.ru",
                    title = title,
                    salaryText = salaryLabel,
                    employer = obj.optJSONObject("company")?.optString("name").orEmpty(),
                    metro = metro,
                    url = link,
                    publishedAt = published,
                )
            }
            return result
        }
    }
}
