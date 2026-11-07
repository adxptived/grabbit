package com.ytloader.app

/**
 * Разбор вывода yt-dlp (D9, D10).
 *
 * Ошибка классифицируется только по последним строкам «ERROR:» и по целым фразам:
 * предупреждения и случайные подстроки («age» в page/usage, «not found» в «ffmpeg not found»,
 * «drm» внутри слов) больше не подменяют настоящую причину.
 */
object YtErrors {
    private val ERROR_LINE = Regex("(^|\\s)ERROR:")
    private val SUBSCRIBERS = Regex("subscribers?[- ]only|only (?:available )?(?:for|to) (?:paid )?subscribers")
    // границы слов: «page restricted» и «usage» — не возрастное ограничение, «hydrm» — не DRM
    private val AGE = Regex("\\bage[- ]?(?:restricted|gate|verification)|confirm your age|inappropriate for some users")
    private val DRM = Regex("\\bdrm[- ]protect|protected by drm\\b|\\bdrm protection|known to use drm\\b")

    /** Последние строки «ERROR:»; если их нет — весь текст без предупреждений и отладочных строк. */
    fun errorPart(raw: String): String {
        val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val errs = lines.filter { ERROR_LINE.containsMatchIn(it) }
        if (errs.isNotEmpty()) return errs.takeLast(3).joinToString("\n")
        return lines.filterNot { it.startsWith("WARNING:") || it.startsWith("[debug]") }
            .joinToString("\n").ifEmpty { raw.trim() }
    }

    /** Предупреждения yt-dlp без повторов — для лога и отчётов (раньше их скрывал --no-warnings). */
    fun warnings(raw: String, max: Int = 10): List<String> =
        raw.lineSequence().map { it.trim() }.filter { it.startsWith("WARNING:") }
            .map { it.removePrefix("WARNING:").trim() }.filter { it.isNotEmpty() }
            .distinct().take(max).toList()

    /** Обрыв или отсутствие связи — такую загрузку стоит повторить, а не показывать ошибку. */
    fun isNetworkError(raw: String): Boolean {
        val r = errorPart(raw).lowercase()
        return NETWORK.any { it in r }
    }

    private val NETWORK = listOf(
        "unable to resolve host", "network is unreachable", "timed out", "connection reset",
        "connection refused", "connection aborted", "temporary failure in name resolution",
        "failed to resolve", "no address associated", "name or service not known",
        "software caused connection abort", "remote end closed connection", "incompleteread",
        "no route to host", "eof occurred in violation of protocol",
        "errno 7]", "errno 101", "errno 104", "errno 110", "errno 111", "errno 113",
    )

    /**
     * На странице нет видео (5.15): ссылка на файл, картинку или обычную страницу. Тогда стоит
     * проверить ссылку как файл или найти на странице картинку, а не показывать ошибку.
     */
    fun isNoVideo(text: String): Boolean {
        val e = errorPart(text).lowercase()
        return NO_VIDEO.any { it in e }
    }

    private val NO_VIDEO = listOf(
        "unsupported url", "no video formats found", "no video could be found", "there's no video",
        "no video in", "does not contain any video", "no media found", "no formats found",
    )

    /** yt-dlp не смог решить JS-проверку YouTube (нет рантайма или он сломан). */
    fun jsChallengeFailed(raw: String): Boolean {
        val r = raw.lowercase()
        return "no supported javascript runtime" in r || "challenge solving failed" in r ||
            "javascript runtime" in r && "ensure you have" in r
    }

    /** Понятное объяснение ошибки yt-dlp. */
    fun human(raw: String): String {
        val all = raw.lowercase()
        val e = errorPart(raw).lowercase()
        fun has(vararg p: String) = p.any { it in e }
        return when {
            AGE.containsMatchIn(e) ->
                "Ограничение по возрасту — войдите в YouTube: Настройки → Аккаунт"
            has("sign in to confirm", "not a bot", "captcha challenge") ->
                "YouTube просит подтвердить, что вы не бот: Настройки → Аккаунт → «Войти в YouTube»"
            has("private video", "video is private") -> "Видео приватное"
            has("members-only", "members only", "join this channel", "channel's members", "channel members") ->
                "Только для спонсоров канала"
            SUBSCRIBERS.containsMatchIn(e) -> "Только для подписчиков — войдите в аккаунт: Настройки → Аккаунт"
            DRM.containsMatchIn(e) ->
                "Видео защищено DRM, скачать нельзя"
            has("available in your country", "available from your location", "available in your region",
                "geo restrict", "geo-restrict", "georestrict", "geo-blocked", "geoblocked") ->
                "Недоступно в вашей стране. Можно попробовать через VPN"
            has("content isn't available", "content isn’t available", "rate-limited by youtube") ->
                "YouTube временно ограничил доступ с вашей сети (до часа). Подождите или смените сеть"
            has("live event will begin", "premieres in", "premiere will begin", "will begin in", "stream will begin",
                "is upcoming", "scheduled stream") ->
                "Трансляция ещё не началась — поставьте загрузку по расписанию"
            has("is offline", "not currently live", "is not live", "stream is offline") -> "Стрим сейчас не идёт"
            has("unsupported url") -> "Сайт не поддерживается"
            has("aria2c exited") -> "Сайт отклонил многопоточную загрузку. В настройках выберите загрузчик «Стандартный»"
            // раньше HTTP-кодов: ошибка субтитров содержит код ответа, но видео тут ни при чём
            has("unable to download video subtitles") ->
                if (has("http error 429", "too many requests")) "Субтитры не скачались: слишком много запросов. Повторите позже или выключите субтитры в настройках"
                else "Не удалось скачать субтитры. Повторите позже или выключите субтитры в настройках"
            jsChallengeFailed(all) && has("http error 403", "requested format is not available", "only images are available",
                "no video formats") ->
                "YouTube не отдал видео: не решена JS-проверка. Обновите движок: Настройки → Движок"
            has("http error 403") && ("older than 90 days" in all || "older than" in e) ->
                "YouTube отклонил запрос: yt-dlp устарел. Обновите движок (нужен интернет без обрывов)"
            has("http error 403") -> "Доступ запрещён (403). Обновите движок yt-dlp или загрузите cookies"
            has("failed to update") -> "Не удалось обновить yt-dlp: обрыв соединения. Попробуйте без VPN или позже"
            has("http error 429", "too many requests") -> "Слишком много запросов. Подождите и повторите"
            has("http error 404", "404: not found") -> "Видео не найдено (404)"
            has("video unavailable", "video is unavailable", "video is no longer available", "video has been removed",
                "been terminated", "video does not exist") -> "Видео недоступно или удалено"
            has("no space left") -> "Недостаточно места на телефоне"
            has("requested format is not available") -> "Выбранное качество недоступно — выберите другое"
            has("ffmpeg not found", "ffprobe not found", "ffmpeg is not installed", "ffprobe and ffmpeg not found") ->
                "Не найден ffmpeg — перезапустите приложение"
            has("netscape format cookies") || has("cookies file") && has("invalid", "does not look like", "could not") ->
                "Файл cookies не читается — загрузите его заново: Настройки → Аккаунт"
            NETWORK.any { it in e } ->
                "Проблема с интернетом. С VPN попробуйте настройку «Только IPv4» или другую сеть"
            else -> "Ошибка: " + lastError(raw)
        }
    }

    /** Что можно сделать с ошибкой — кнопки в карточке ошибки (5.9). */
    enum class Fix { UPDATE_ENGINE, LOGIN, OTHER_QUALITY, NO_SUBS, STANDARD_DOWNLOADER, IPV4, CLEAR_CACHE, REPORT }

    /**
     * Подходящие действия по тексту ошибки: не больше двух «лечащих» и «Отправить отчёт».
     * [message] — заголовок ошибки задачи (там, например, «Мало места…» от проверки D12).
     */
    fun fixes(raw: String, message: String = "", ipv4On: Boolean = false, hasCookies: Boolean = false): List<Fix> {
        val all = raw.lowercase()
        val e = errorPart(raw).lowercase()
        fun has(vararg p: String) = p.any { it in e }
        val out = mutableListOf<Fix>()
        when {
            message.startsWith("Мало места") || has("no space left") -> out += Fix.CLEAR_CACHE
            has("unable to download video subtitles") -> out += Fix.NO_SUBS
            has("aria2c exited") -> out += Fix.STANDARD_DOWNLOADER
            has("requested format is not available") -> { out += Fix.OTHER_QUALITY; out += Fix.UPDATE_ENGINE }
            AGE.containsMatchIn(e) || SUBSCRIBERS.containsMatchIn(e) ||
                has("sign in to confirm", "not a bot", "members-only", "members only", "join this channel",
                    "private video", "video is private", "netscape format cookies") ||
                "cookies are no longer valid" in all -> out += Fix.LOGIN
            jsChallengeFailed(all) -> out += Fix.UPDATE_ENGINE
            has("http error 403") -> { out += Fix.UPDATE_ENGINE; if (!hasCookies) out += Fix.LOGIN else out += Fix.OTHER_QUALITY }
            has("content isn't available", "content isn’t available", "rate-limited by youtube", "http error 429", "too many requests") ->
                if (!hasCookies) out += Fix.LOGIN
            isNetworkError(raw) -> if (!ipv4On) out += Fix.IPV4
            // от нас не зависит: DRM, геоблокировка, удалённое видео, не начавшийся стрим
            DRM.containsMatchIn(e) || has("not available in your country", "geo restrict", "geo-restrict", "video unavailable",
                "http error 404", "private", "will begin", "premieres in", "is upcoming", "not currently live", "unsupported url") -> Unit
            else -> out += Fix.UPDATE_ENGINE
        }
        return out.distinct().take(2) + Fix.REPORT
    }

    /** YouTube просит подтвердить, что вы не бот (обычно из-за IP: VPN, общий адрес оператора). */
    fun isBotCheck(raw: String): Boolean = "not a bot" in raw.lowercase()

    /** Текст последней ошибки без «ERROR:» (или последняя содержательная строка). */
    fun lastError(raw: String): String {
        val line = raw.lineSequence().lastOrNull { it.contains("ERROR:") }?.substringAfter("ERROR:")?.trim()
            ?: raw.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("WARNING:") }
        return (line ?: raw.trim()).take(160).ifEmpty { raw.take(160) }
    }
}
