package com.ebookreader.data.backup

import com.ebookreader.data.local.entity.BookEntity
import com.ebookreader.data.local.entity.ReadingSessionEntity
import com.ebookreader.domain.model.SessionSnapshot
import com.ebookreader.domain.model.bookMatchKey
import kotlin.math.absoluteValue

/** What an import does to the reading history: sittings to add, and sittings to lengthen. */
internal class SessionMerge(
    val added: List<ReadingSessionEntity>,
    val extended: List<Extended>,
) {
    /** A sitting already here, as it should be from now on, and the time that is new in it. */
    class Extended(val session: ReadingSessionEntity, val newSeconds: Long)

    /** New reading time per book id. */
    fun secondsByBook(): Map<Long, Long> {
        val out = HashMap<Long, Long>()
        added.forEach { out.merge(it.bookId, it.durationSeconds, Long::plus) }
        extended.forEach { out.merge(it.session.bookId, it.newSeconds, Long::plus) }
        return out
    }
}

/**
 * Sorts [incoming] sittings into the ones this device does not have, the ones that went on
 * after it last heard of them, and the rest.
 *
 * Matching on exact (book, end, duration) used to be enough, but a sitting's end and
 * duration both move as it is extended, and the v4 -> v5 migration rewrote old rows for the
 * same reason. So overlap decides instead: nobody reads the same book in two places at
 * once, which makes two overlapping sittings for one book the same sitting. Incoming rows
 * are checked against each other as well, since one file can contain two exports of the
 * same history.
 *
 * A sitting is looked for under its book's id and under its title: the ids of books that
 * are not in the library are made up on import, and a book renamed on one device keeps the
 * old title on the sittings the other one has.
 */
internal fun mergeSessions(
    incoming: List<ReadingSessionEntity>,
    existing: List<ReadingSessionEntity>,
): SessionMerge {
    val byId = HashMap<Long, MutableList<ReadingSessionEntity>>()
    val byTitle = HashMap<String, MutableList<ReadingSessionEntity>>()
    fun remember(s: ReadingSessionEntity) {
        byId.getOrPut(s.bookId) { mutableListOf() } += s
        byTitle.getOrPut(titleKey(s.bookTitle)) { mutableListOf() } += s
    }
    existing.forEach(::remember)

    val added = mutableListOf<ReadingSessionEntity>()
    val extended = LinkedHashMap<Long, SessionMerge.Extended>()
    // The longest first of those that began together: the others are earlier versions of it.
    for (session in incoming.sortedWith(compareBy({ it.startedAt }, { -it.timestamp }))) {
        val overlapping = (byId[session.bookId].orEmpty() + byTitle[titleKey(session.bookTitle)].orEmpty())
            .filter { session.startedAt <= it.timestamp && it.startedAt <= session.timestamp }
            .distinct()
        if (overlapping.isEmpty()) {
            added += session
            remember(session)
            continue
        }
        // The start never moves. The same one with a later end is this sitting, gone on
        // with on the other device after the last sync.
        val same = overlapping.singleOrNull() ?: continue
        if (same.id != 0L && same.id !in extended && same.startedAt == session.startedAt &&
            session.timestamp > same.timestamp && session.durationSeconds > same.durationSeconds
        ) {
            val longer = same.copy(durationSeconds = session.durationSeconds, timestamp = session.timestamp)
            // What the rest of the file has within the added stretch is part of it.
            remember(longer)
            extended[same.id] = SessionMerge.Extended(
                longer,
                newSeconds = session.durationSeconds - same.durationSeconds,
            )
        }
    }
    return SessionMerge(added, extended.values.toList())
}

/**
 * Finds the book of this library that a backup's titles stand for.
 *
 * @param sessions the reading history here, which still knows books by earlier titles.
 */
internal class BookMatcher(
    private val books: List<BookEntity>,
    private val sessions: List<ReadingSessionEntity>,
) {
    private val byKey = books.groupBy { bookMatchKey(it.title, it.author) }
    private val byTitle = books.groupBy { titleKey(it.title) }
    private val ids = books.mapTo(HashSet()) { it.id }
    private val sessionsByTitle = sessions.filter { it.bookId in ids }.groupBy { titleKey(it.bookTitle) }

    /** The same title, author and format: an EPUB's place means nothing in a PDF of it. */
    fun exact(title: String, author: String, format: String): BookEntity? =
        byKey[bookMatchKey(title, author)]?.lastOrNull { it.format == format }

    /** The library id of every one of [incoming], or a made-up one for a book not here. */
    fun resolve(incoming: List<SessionSnapshot>): List<Long> {
        val ids = incoming.groupBy { Triple(it.bookTitle, it.bookAuthor, it.bookFormat) }.mapValues { (book, sittings) ->
            val (title, author, format) = book
            val named = byKey[bookMatchKey(title, author)].orEmpty()
            named.singleOrNull()?.id
                ?: named.lastOrNull { it.format == format }?.id
                ?: bookOfOverlap(title, sittings)
                ?: named.firstOrNull()?.id
                // A sitting whose book had gone from the device that wrote the file carries
                // no author (the history outlives the book; its author does not). Its title
                // still finds the book here when only one book has that title.
                ?: byTitle[titleKey(title)]?.singleOrNull()?.id?.takeIf { author.isBlank() }
                ?: syntheticBookId(bookMatchKey(title, author))
        }
        return incoming.map { ids.getValue(Triple(it.bookTitle, it.bookAuthor, it.bookFormat)) }
    }

    /**
     * The book here that has some of the same [sittings] under the same title: the one they
     * belong to, whatever it or its author has been renamed to since.
     */
    private fun bookOfOverlap(title: String, sittings: List<SessionSnapshot>): Long? {
        val here = sessionsByTitle[titleKey(title)] ?: return null
        return here.filter { h -> sittings.any { it.startedAt <= h.timestamp && h.startedAt <= it.timestamp } }
            .groupingBy { it.bookId }.eachCount().maxByOrNull { it.value }?.key
    }
}

internal fun titleKey(title: String): String = title.trim().lowercase()

/**
 * Id for a session whose book is not in this library. Negative so it can never collide
 * with a real (autoincrement, positive) row id, and derived from the title so repeated
 * imports of the same orphan land on the same id instead of piling up duplicates.
 */
private fun syntheticBookId(matchKey: String): Long =
    -(matchKey.hashCode().toLong().absoluteValue + 1)
