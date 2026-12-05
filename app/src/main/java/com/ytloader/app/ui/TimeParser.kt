package com.ytloader.app.ui

import com.ytloader.app.R
import com.ytloader.app.str

/**
 * Строгий разбор времени фрагмента (U-06): запрещает отрицательные числа, секунд/минут >= 60,
 * переполнение и границы больше длительности видео.
 */
internal object TimeParser {

    sealed interface Result {
        data class Ok(val seconds: Long) : Result
        data class Error(val message: String) : Result
    }

    data class RangeResult(
        val startSec: Long?,
        val endSec: Long?,
        val startError: String?,
        val endError: String?,
    ) {
        val isValid: Boolean get() = startError == null && endError == null && startSec != null && endSec != null
    }

    private val DIGITS = Regex("^\\d+$")
    private const val MAX_SECONDS = 24L * 3600L

    fun parseStrict(raw: String, maxDurationSec: Long? = null): Result {
        val text = raw.trim()
        val formatError = precheckFormatError(text)
        if (formatError != null) return Result.Error(formatError)
        val nums = text.split(':').mapNotNull { it.toLongOrNull() }
        val total = computeTotalSeconds(nums)
        if (total is Result.Error) return total
        val sec = (total as Result.Ok).seconds
        val cap = maxDurationSec?.takeIf { it > 0L } ?: MAX_SECONDS
        if (sec > cap) {
            val label = formatDuration(cap).ifEmpty { "${cap}s" }
            return Result.Error(str(R.string.trim_err_exceeds, label))
        }
        return total
    }

    private fun precheckFormatError(text: String): String? = when {
        text.isEmpty() -> str(R.string.trim_err_format)
        text.startsWith("-") -> str(R.string.trim_err_negative)
        text.split(':').let { it.isEmpty() || it.size > 3 || it.any { p -> !DIGITS.matches(p) } } ->
            str(R.string.trim_err_format)
        else -> null
    }

    private fun computeTotalSeconds(nums: List<Long>): Result = when (nums.size) {
        1 -> Result.Ok(nums[0])
        2 -> if (nums[1] >= 60L) Result.Error(str(R.string.trim_err_range)) else Result.Ok(nums[0] * 60L + nums[1])
        3 -> when {
            nums[1] >= 60L || nums[2] >= 60L -> Result.Error(str(R.string.trim_err_range))
            nums[0] > 999L -> Result.Error(str(R.string.trim_err_format))
            else -> Result.Ok(nums[0] * 3600L + nums[1] * 60L + nums[2])
        }
        else -> Result.Error(str(R.string.trim_err_format))
    }

    fun validateRange(startRaw: String, endRaw: String, durationSec: Long): RangeResult {
        val cap = durationSec.takeIf { it > 0L }
        val sRes = parseStrict(startRaw, cap)
        val eRes = parseStrict(endRaw, cap)
        val sVal = (sRes as? Result.Ok)?.seconds
        val eVal = (eRes as? Result.Ok)?.seconds
        val sErr = (sRes as? Result.Error)?.message
        val eErr = when {
            eRes is Result.Error -> eRes.message
            sVal != null && eVal != null && eVal <= sVal -> str(R.string.home_pozzhe_nachala)
            else -> null
        }
        return RangeResult(sVal, eVal, sErr, eErr)
    }
}
