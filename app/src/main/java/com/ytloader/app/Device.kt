package com.ytloader.app

import android.media.MediaCodecList
import android.os.Build

/** Возможности телефона, от которых зависит выбор формата. */
object Device {
    /**
     * Есть ли аппаратный декодер AV1 (D13). Без него AV1 декодируется процессором: видео
     * выше 720p тормозит и быстро разряжает батарею. До Android 10 признак «аппаратный» недоступен —
     * считаем аппаратными декодеры не от Google (программные называются c2.android.* / OMX.google.*).
     */
    val av1Hardware: Boolean by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
                !c.isEncoder && c.supportedTypes.any { it.equals("video/av01", ignoreCase = true) } &&
                    if (Build.VERSION.SDK_INT >= 29) c.isHardwareAccelerated
                    else !c.name.startsWith("c2.android.") && !c.name.startsWith("OMX.google.")
            }
        }.getOrDefault(false)
    }
}
