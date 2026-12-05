package com.ytloader.app

import androidx.annotation.StringRes

/**
 * Текст интерфейса из res/values/strings.xml там, где под рукой нет Context
 * (объекты, адаптеры). Без аргументов строка не форматируется — «%» в ней безопасен.
 */
fun str(@StringRes id: Int, vararg args: Any?): String =
    if (args.isEmpty()) App.instance.getString(id) else App.instance.getString(id, *args)
