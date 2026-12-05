package com.ytloader.app.ui

import android.os.SystemClock
import android.widget.ImageView
import coil.dispose
import coil.load
import com.ytloader.app.R
import java.io.File

/**
 * Превью без мигания (5.14). Coil в начале каждого load() очищает картинку, поэтому превью
 * «пропадало»: при повторном показе той же картинки, когда ссылка сменялась сохранённым файлом
 * и когда приходила картинка лучшего качества. Теперь:
 * - та же картинка той же записи не перезагружается;
 * - сохранённая копия ([File]) уже показанной картинки ничего не меняет на экране;
 * - новая картинка той же записи проявляется поверх прежней, а при ошибке прежняя остаётся;
 * - пока первая картинка ещё грузится, следующая ждёт её и не обрывает почти готовую загрузку;
 * - не загрузилась (пропала сеть) — при следующем обновлении строки, но не чаще [RETRY_MS], пробуем снова.
 */
internal object ThumbPlan {
    enum class Act {
        /** Ничего не делать: уже показано или грузится */
        SKIP,
        /** Обычная загрузка (другая запись или показывать пока нечего) */
        FRESH,
        /** Загрузить поверх показанной картинки, не очищая её */
        OVER,
        /** Дождаться текущей загрузки, потом загрузить эту */
        QUEUE,
        /** Сохранённая копия показанной картинки — запомнить без перезагрузки */
        ADOPT,
    }

    /** Не чаще, чем раз в столько, повторяем картинку, которая не загрузилась. */
    const val RETRY_MS = 8_000L

    /**
     * [requested] — последняя запрошенная модель этой записи, [shown] — показанная сейчас
     * (null — для этой записи ещё ничего не показано), [loading] — идёт загрузка,
     * [retry] — запрошенная картинка не загрузилась и пора попробовать снова.
     */
    fun decide(sameItem: Boolean, requested: Any?, shown: Any?, loading: Boolean, model: Any?, retry: Boolean = false): Act = when {
        !sameItem -> Act.FRESH
        model == requested && !(retry && !loading) -> Act.SKIP
        // у записи пропала ссылка — оставляем то, что уже видно
        model == null -> Act.SKIP
        // сохранённая копия той же картинки; значок вида (файл без картинки) — не та же картинка
        model is File && shown != null && shown !is Int -> Act.ADOPT
        // файл на телефоне открывается быстрее, чем дойдёт картинка из сети
        loading && shown == null && model is File -> Act.FRESH
        loading -> Act.QUEUE
        shown != null -> Act.OVER
        else -> Act.FRESH
    }
}

private class ThumbState(val item: String) {
    var requested: Any? = null
    var shown: Any? = null
    var loading = false
    var pending: Any? = null
    var hasPending = false
    /** Когда запрошенная картинка не загрузилась (0 — не было ошибки) */
    var failedAt = 0L
}

/** Показать превью записи [item] (ID задачи, ID видео YouTube или ссылка). */
fun ImageView.showThumb(model: Any?, item: String) {
    val old = getTag(R.id.thumb_state) as? ThumbState
    val st = old?.takeIf { it.item == item }
    if (st != null && st.hasPending) {
        // ждём текущую загрузку: важна только последняя просьба
        if (model == st.requested || model == null) { st.hasPending = false; st.pending = null }
        else st.pending = model
        return
    }
    val retry = st != null && st.failedAt > 0 && SystemClock.elapsedRealtime() - st.failedAt >= ThumbPlan.RETRY_MS
    when (ThumbPlan.decide(st != null, st?.requested, st?.shown, st?.loading == true, model, retry)) {
        ThumbPlan.Act.SKIP -> Unit
        ThumbPlan.Act.ADOPT -> st?.requested = model
        ThumbPlan.Act.QUEUE -> st?.let { it.pending = model; it.hasPending = true }
        ThumbPlan.Act.FRESH -> {
            val ns = st ?: ThumbState(item).also { setTag(R.id.thumb_state, it) }
            start(ns, model, over = false)
        }
        ThumbPlan.Act.OVER -> st?.let { start(it, model, over = true) }
    }
}

/** Что сейчас показано для записи [item] (для новой задачи — та же картинка из кэша, без второй загрузки). */
fun ImageView.shownThumb(item: String): Any? =
    (getTag(R.id.thumb_state) as? ThumbState)?.takeIf { it.item == item }?.shown

private fun ImageView.start(st: ThumbState, model: Any?, over: Boolean) {
    // 5.15: значок вида (файл, субтитры, звук) — векторный ресурс, ставится сразу, без загрузчика
    if (model is Int) {
        dispose()
        setImageResource(model)
        st.requested = model
        st.shown = model
        st.loading = false
        st.failedAt = 0L
        finish(st)
        return
    }
    val current = if (over) drawable else null
    st.requested = model
    st.loading = true
    st.failedAt = 0L
    load(model) {
        crossfade(true)
        if (current != null) {
            placeholder(current)
            error(current)
        }
        listener(
            onSuccess = { _, _ ->
                if (active(st, model)) { st.shown = model; finish(st) }
            },
            onError = { _, _ ->
                if (active(st, model)) { st.failedAt = SystemClock.elapsedRealtime(); finish(st) }
            },
            onCancel = { if (active(st, model)) st.loading = false },
        )
    }
}

private fun ImageView.active(st: ThumbState, model: Any?) =
    getTag(R.id.thumb_state) === st && st.requested == model

private fun ImageView.finish(st: ThumbState) {
    st.loading = false
    if (!st.hasPending) return
    val next = st.pending
    st.pending = null
    st.hasPending = false
    showThumb(next, st.item)
}
