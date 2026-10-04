package com.nuanke.focus.diary

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
data class DiaryEntry(
    val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = System.currentTimeMillis(),
    // Old JSON may omit a date that equaled the serializer's then-current default.
    // Recover that date from creation, never from the day the diary is reopened.
    val date: String = Instant.ofEpochMilli(createdAt).atZone(ZoneId.systemDefault()).toLocalDate().toString(),
    val title: String = "",
    val body: String = "",
    val mood: String = "",
    val tags: String = "",
    val photos: List<String> = emptyList(),
    val updatedAt: Long = createdAt,
    val deletedAt: Long? = null,
    // Null means a pre-0.3.1 entry. Never default old records to the time of decoding.
    val time: String? = null,
) {
    val recordedTime: String get() = time ?: creationTime(ZoneId.systemDefault())
    fun withRecordedTime(zone: ZoneId = ZoneId.systemDefault()): DiaryEntry =
        if (time != null) this else copy(time = creationTime(zone))
    private fun creationTime(zone: ZoneId): String = Instant.ofEpochMilli(createdAt).atZone(zone).format(TIME_FORMAT)
    val isEmpty: Boolean get() = title.isBlank() && body.isBlank() && photos.isEmpty() && mood.isBlank() && tags.isBlank()
    fun matches(query: String): Boolean = query.isBlank() ||
        listOf(title, body, tags, mood).any { it.contains(query.trim(), ignoreCase = true) }
    fun expired(now: Long): Boolean = deletedAt?.let { now >= it && now - it >= TRASH_RETENTION } ?: false
    fun validated(): DiaryEntry = apply {
        require(UUID.fromString(id).toString() == id)
        require(LocalDate.parse(date).toString() == date)
        require(time == null || TIME_PATTERN.matches(time))
        require(title.length <= 120 && body.length <= 100_000 && mood.length <= 20 && tags.length <= 120)
        require(photos.size <= MAX_PHOTOS && photos.distinct().size == photos.size)
        photos.forEach { require(UUID.fromString(it).toString() == it) }
        require(createdAt >= 0 && updatedAt >= 0 && (deletedAt == null || deletedAt >= 0))
    }
    companion object {
        private val TIME_PATTERN = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
        val NEWEST_FIRST: Comparator<DiaryEntry> = compareByDescending<DiaryEntry> { it.date }
            .thenByDescending { it.recordedTime }.thenByDescending { it.createdAt }.thenBy { it.id }

        fun create(clock: Clock = Clock.systemDefaultZone()): DiaryEntry {
            val instant = clock.instant()
            val local = instant.atZone(clock.zone)
            return DiaryEntry(date = local.toLocalDate().toString(), time = local.format(TIME_FORMAT), createdAt = instant.toEpochMilli())
        }

        const val MAX_PHOTOS = 6
        const val TRASH_RETENTION = 30L * 24 * 60 * 60 * 1_000
        const val MAX_TOTAL_CHARS = 4_000_000
    }
}

@Serializable
data class DiaryArchive(val format: Int = 1, val entries: List<DiaryEntry>) {
    fun validated(): DiaryArchive = apply {
        require(format == 1 && entries.size <= 10_000)
        require(entries.map { it.id }.distinct().size == entries.size)
        entries.forEach { it.validated() }
        require(entries.sumOf { it.title.length.toLong() + it.body.length + it.mood.length + it.tags.length } <= DiaryEntry.MAX_TOTAL_CHARS)
        val photos = entries.flatMap { it.photos }
        require(photos.distinct().size == photos.size)
    }
}
