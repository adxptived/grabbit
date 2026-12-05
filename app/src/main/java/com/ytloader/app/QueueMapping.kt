package com.ytloader.app

import com.ytloader.app.data.TaskEntity
import org.json.JSONArray

/**
 * A-03: соответствие между моделью UI/сервиса [DownloadTask] и строкой Room.
 * Массивы хранятся JSON-строками: их длина — единицы элементов, отдельные таблицы не нужны.
 */
internal fun DownloadTask.toEntity(): TaskEntity = TaskEntity(
    id = id, url = url, title = title, thumbnail = thumbnail, platform = platform,
    quality = quality, selector = selector, audioOnly = audioOnly, section = section,
    infoJson = infoJson, folder = folder, prefix = prefix, referer = referer,
    startAt = startAt, job = job, status = status.name, attempt = attempt,
    pendingDest = pendingDest, destinationError = destinationError,
    deferredDestinations = JSONArray(deferredDestinations).toString(),
    savingSource = savingSource, interruptedResume = interruptedResume,
    stage = stage.name, progress = progress, partProgress = partProgress,
    part = part, parts = parts, downloaded = downloaded, total = total,
    speed = speed, speedBps = speedBps, eta = eta, fragment = fragment,
    connections = connections, message = message,
    createdAt = createdAt, startedAt = startedAt, finishedAt = finishedAt,
    fileSize = fileSize, resultUri = resultUri, mime = mime, savedPath = savedPath,
    error = error, noSubs = noSubs, allowMetered = allowMetered, expectedSize = expectedSize,
    actual = actual, preciseCut = preciseCut, userAgent = userAgent, wait = wait.name,
    sequentialBatch = sequentialBatch, preferredHeight = preferredHeight,
    allowBestFallback = allowBestFallback, availableHeights = JSONArray(availableHeights).toString(),
    speedLimitKbps = speedLimitKbps, requireWifi = requireWifi, requireCharging = requireCharging,
    windowStartHour = windowStartHour, windowEndHour = windowEndHour,
    fileMissing = fileMissing, targetSizeMb = targetSizeMb, originalSizeBytes = originalSizeBytes,
)

internal fun TaskEntity.toTask(): DownloadTask = DownloadTask(
    id = id, url = url, title = title, thumbnail = thumbnail, platform = platform,
    quality = quality, selector = selector, audioOnly = audioOnly, section = section,
    infoJson = infoJson, folder = folder, prefix = prefix, referer = referer,
    startAt = startAt, job = job,
    status = runCatching { Status.valueOf(status) }.getOrDefault(Status.ERROR),
    attempt = attempt, pendingDest = pendingDest, destinationError = destinationError,
    deferredDestinations = strings(deferredDestinations),
    savingSource = savingSource, interruptedResume = interruptedResume,
    stage = runCatching { Stage.valueOf(stage) }.getOrDefault(Stage.WAITING),
    progress = progress, partProgress = partProgress, part = part, parts = parts,
    downloaded = downloaded, total = total, speed = speed, speedBps = speedBps,
    eta = eta, fragment = fragment, connections = connections, message = message,
    createdAt = createdAt, startedAt = startedAt, finishedAt = finishedAt,
    fileSize = fileSize, resultUri = resultUri, mime = mime, savedPath = savedPath,
    error = error, noSubs = noSubs, allowMetered = allowMetered, expectedSize = expectedSize,
    actual = actual, preciseCut = preciseCut, userAgent = userAgent,
    wait = runCatching { Wait.valueOf(wait) }.getOrDefault(Wait.QUEUE),
    sequentialBatch = sequentialBatch, preferredHeight = preferredHeight,
    allowBestFallback = allowBestFallback, availableHeights = ints(availableHeights),
    speedLimitKbps = speedLimitKbps, requireWifi = requireWifi, requireCharging = requireCharging,
    windowStartHour = windowStartHour, windowEndHour = windowEndHour,
    fileMissing = fileMissing, targetSizeMb = targetSizeMb, originalSizeBytes = originalSizeBytes,
)

private fun strings(json: String): List<String> = runCatching {
    val a = JSONArray(json)
    (0 until a.length()).map { a.getString(it) }
}.getOrDefault(emptyList())

private fun ints(json: String): List<Int> = runCatching {
    val a = JSONArray(json)
    (0 until a.length()).map { a.optInt(it) }.filter { it > 0 }
}.getOrDefault(emptyList())
