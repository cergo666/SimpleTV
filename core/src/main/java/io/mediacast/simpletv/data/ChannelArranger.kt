package io.mediacast.simpletv.data

/**
 * Фильтры и порядок каналов поверх объединённого списка источников:
 * скрытие SD-дублей, объединение OTT-версий, каналов других часовых поясов,
 * фильтрация каналов для взрослых, общепринятый порядок первых 20 кнопок.
 */
object ChannelArranger {
    data class Options(
        val hideSdDuplicates: Boolean,
        val hideTimezones: Boolean,
        val standardOrder: Boolean,
        val mergeOtt: Boolean = true,
        val hideAdult: Boolean = true,
        val preferMaxQuality: Boolean = true,
    )

    /**
     * Первый и второй мультиплексы цифрового ТВ России (общероссийские обязательные
     * общедоступные каналы, «кнопки» 1–20 в LCN приставок и пультов).
     */
    private val standard: List<List<String>> =
        listOf(
            listOf("первый канал", "первый", "1 канал"),
            listOf("россия 1", "россия"),
            listOf("матч тв", "матч", "матч!"),
            listOf("нтв"),
            listOf("пятый канал", "5 канал", "петербург 5 канал"),
            listOf("россия к", "россия культура", "культура"),
            listOf("россия 24"),
            listOf("карусель"),
            listOf("отр"),
            listOf("тв центр", "твц", "тв центр москва"),
            listOf("рен тв", "рен"),
            listOf("спас"),
            listOf("стс"),
            listOf("домашний"),
            listOf("тв 3", "тв3"),
            listOf("пятница", "пятница!"),
            listOf("звезда"),
            listOf("мир"),
            listOf("тнт"),
            listOf("муз тв"),
        ).map { aliases -> aliases.map { Text.looseKey(it) } }

    /**
     * "Первый канал +4", "Россия 1 (+2)", "НТВ (Восток)", "СТС +7 HD", "ТНТ (UTC+3)".
     *
     * Android не поддерживает inline-флаг U (UNICODE_CHARACTER_CLASS): `(?iuU)`
     * падает с PatternSyntaxException при загрузке класса. Кириллица в шаблоне
     * уже задана явно, поэтому достаточно `(?iu)`.
     */
    private val tzRegex =
        Regex(
            """(?iu)(\s|\()[+\-−]\s?\d{1,2}(\s?ч\.?)?\)?(\s|$)|\(\s*(восток|орбита|дальний восток|сибирь|урал)\s*\)|\bорбита\b|\butc\s?[+\-]\s?\d""",
        )

    private val adultRegex =
        Regex(
            """(?iu)\b(18\+|xxx|brazzers|hustler|babes|playboy|exxxotica|dorcel|penthouse|candy|erox|erotika|erotic|эротика|эрокс|шалун|flirt)\b|русская\s*ночь|ночной\s*клуб|red\s*lips|blue\s*hustler|barely\s*legal""",
        )
    private val adultGroupRegex =
        Regex(
            """(?i)взросл|18\+|xxx|эротик|adult|ночн|night|секс|porn|порно""",
        )

    fun isAdult(
        name: String,
        group: String?,
    ): Boolean = (group != null && adultGroupRegex.containsMatchIn(group)) || adultRegex.containsMatchIn(name)

    fun isOtherTimezone(name: String): Boolean = tzRegex.containsMatchIn(name)

    fun isUhd(name: String): Boolean {
        val k = Text.channelKey(name)
        return uhdRegex.containsMatchIn(k)
    }

    fun isHd(name: String): Boolean {
        val k = Text.channelKey(name)
        return uhdRegex.containsMatchIn(k) || hdRegex.containsMatchIn(k)
    }

    private val uhdRegex = Regex("""(?:^| )(?:[48] ?[kк]|uhd|2160(?: ?p)?)(?: |$)""")
    private val hdRegex = Regex("""\b(hd|fhd|1080(?: ?p)?|720(?: ?p)?)\b""")

    /** "Первый канал HD (OTT)", "ТНТ (OTT)", "СТС OTT", "Ю [OTT]". */
    private val ottRegex = Regex("""(?iu)(?<![\p{L}\d])(?:ott|отт)(?![\p{L}\d])""")
    private val ottMarkerRegex = Regex("""(?iu)\s*[(\[]?\s*(?<![\p{L}\d])(?:ott|отт)(?![\p{L}\d])\s*[)\]]?""")

    fun isOtt(name: String): Boolean = ottRegex.containsMatchIn(name)

    fun cleanOtt(name: String): String =
        name
            .replace(ottMarkerRegex, " ")
            .replace(spaces, " ")
            .trim()

    private fun variantScore(v: StreamVariant): Int {
        val u = v.url.lowercase()
        val s = v.sourceName.lowercase()
        var score = 100
        if (u.contains("4k") || u.contains("uhd") || u.contains("2160") || s.contains("4k") || s.contains("uhd")) {
            score = 400
        } else if (u.contains("1080") || u.contains("fhd") || s.contains("1080") || s.contains("fhd")) {
            score = 300
        } else if (u.contains("720") || u.contains("hd") || s.contains("hd")) {
            score = 200
        }
        return score
    }

    private fun sourcePriority(v: StreamVariant): Int =
        when (v.sourceId) {
            "beeline" -> 0
            "wink" -> if (isOtt(v.sourceName)) 1 else 2
            else -> 3
        }

    private val sdPath = Regex("""/(?:ch_[^/]*sd|sd)(?:[_.-]|/|$)""", RegexOption.IGNORE_CASE)

    private fun isExplicitSd(v: StreamVariant): Boolean = sdPath.containsMatchIn(v.url.substringBefore('?').substringBefore('#'))

    fun arrange(
        list: List<Channel>,
        o: Options,
    ): List<Channel> {
        var out = list
        if (o.hideAdult) out = out.filter { !isAdult(it.name, it.group) }
        if (o.hideTimezones) out = out.filter { !isOtherTimezone(it.name) }
        out = consolidate(out, o)
        if (o.standardOrder) out = order(out, o.preferMaxQuality)
        val order =
            compareBy<StreamVariant> { sourcePriority(it) }
                .thenByDescending { if (o.preferMaxQuality) variantScore(it) else 0 }
        out =
            out.map { channel ->
                val variants =
                    if (o.hideSdDuplicates && isHd(channel.name)) {
                        channel.variants.filterNot(::isExplicitSd).ifEmpty { channel.variants }
                    } else {
                        channel.variants
                    }
                channel.copy(variants = variants.sortedWith(order))
            }
        return out.mapIndexed { i, ch -> ch.copy(number = i + 1) }
    }

    private val slots = standard.flatMapIndexed { index, aliases -> aliases.map { it to index } }.toMap()
    private val aliases =
        mapOf(
            "иллюзион +" to "иллюзион+",
            "феникс плюс кино" to "феникс+ кино",
            "настоящее страшное тв" to "настоящее страшное телевидение",
            "кухня тв" to "кухня",
            "fashion tv" to "fashiontv",
            "food time" to "foodtime",
            "udar" to "удар",
            "amedia 1" to "a 1",
            "amedia 2" to "a 2",
            "kinoliving" to "киноливинг",
            "видеокассета" to "vhs ka",
            "телеканал 360" to "360",
            "365 дней" to "365 дней тв",
            "magnat" to "магнат",
            "наука 2 0" to "наука",
            "техно 24" to "т 24",
            "top secret" to "совершенно секретно",
            "bridge tv" to "bridge",
            "bridge tv classic" to "bridge classic",
            "bridge tv hits" to "bridge hits",
            "bridge tv русский хит" to "bridge русский хит",
            "vostok tv" to "восток тв",
            "жара tv" to "жара",
            "ru tv" to "ру тв",
            "musicbox russia" to "music box russian",
            "women s magazine" to "женский журнал",
            "zooпарк" to "зоопарк",
            "rtg" to "rtg tv",
        )
    private val quality = Regex("""(?:^| )(?:hd|fhd|uhd|sd|[48] ?[kк]|(?:720|1080|2160)(?: ?p)?)(?= |$)""")
    private val spaces = Regex("""\s+""")

    // Use whole channel names, never prefixes such as "Матч" in "Матч! Арена".
    private fun family(name: String): String {
        val key =
            Text
                .channelKey(cleanOtt(name))
                .replace(quality, " ")
                .replace(spaces, " ")
                .trim()
        return slots[key]?.let { standard[it].first() } ?: aliases[key] ?: key
    }

    private fun consolidate(
        list: List<Channel>,
        o: Options,
    ): List<Channel> {
        val groups =
            list.groupBy { ch ->
                val tier =
                    when {
                        isUhd(ch.name) -> 2
                        !o.hideSdDuplicates && isHd(ch.name) -> 1
                        else -> 0
                    }
                Triple(family(ch.name).ifEmpty { ch.key }, tier, !o.mergeOtt && isOtt(ch.name))
            }
        return groups.values.map { group ->
            if (group.size == 1) return@map group.first()
            // Keep quality provenance until selection: an SD URL need not contain "SD".
            val hd = group.filter { isHd(it.name) && it.variants.any { v -> !isExplicitSd(v) } }
            val selected = if (o.hideSdDuplicates && hd.isNotEmpty()) hd else group
            val base = selected.firstOrNull { !isOtt(it.name) } ?: selected.first()
            val variants =
                selected.flatMap { ch ->
                    if (!isOtt(ch.name) || isOtt(base.name)) {
                        ch.variants
                    } else {
                        ch.variants.map { v ->
                            if (isOtt(v.sourceName)) v else v.copy(sourceName = "${v.sourceName} (OTT)")
                        }
                    }
                }
            base.copy(variants = variants.distinctBy { it.url })
        }
    }

    private val sports = Regex("""^(?:спорт|sports?\b)""")
    private val movies = Regex("""^(?:кино|фильм|сериал|movies?\b|films?\b|cinema\b)""")

    private fun order(
        list: List<Channel>,
        preferMaxQuality: Boolean,
    ): List<Channel> {
        val buttons = arrayOfNulls<Channel>(standard.size)
        val sportsChannels = ArrayList<Channel>()
        val movieChannels = ArrayList<Channel>()
        val rest = LinkedHashMap<String, MutableList<Channel>>()
        for (ch in list) {
            val i = slots[family(ch.name)] ?: continue
            val current = buttons[i]
            if (current == null || (isHd(current.name) != preferMaxQuality && isHd(ch.name) == preferMaxQuality)) {
                buttons[i] = ch
            }
        }
        val first = buttons.filterNotNull()
        val used = first.mapTo(HashSet()) { it.key }
        for (ch in list) {
            if (ch.key in used) continue
            val group = ch.group.trim().lowercase()
            when {
                sports.containsMatchIn(group) -> sportsChannels += ch
                movies.containsMatchIn(group) -> movieChannels += ch
                else -> rest.getOrPut(group) { ArrayList() } += ch
            }
        }
        return first + sportsChannels + movieChannels + rest.values.flatten()
    }
}
