package io.github.korenkrita.simulsub.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.korenkrita.simulsub.domain.CommitOutcome
import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.SegmentId
import io.github.korenkrita.simulsub.domain.SegmentStatus
import io.github.korenkrita.simulsub.domain.SessionId
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.domain.SubtitleRepository
import io.github.korenkrita.simulsub.domain.SubtitleSegment

class SqliteSubtitleRepository(context: Context) : SubtitleRepository {
    private val helper = SubtitleDbHelper(context.applicationContext)

    override fun commit(segment: SubtitleSegment): CommitOutcome {
        require(segment.status == SegmentStatus.COMMITTED) { "Only committed subtitles can be persisted" }
        require(segment.sourceText.isNotBlank() && segment.translatedText.isNotBlank()) {
            "A committed subtitle must contain both source and translation"
        }
        val db = helper.writableDatabase
        var outcome = CommitOutcome.INSERTED
        db.beginTransaction()
        try {
            val oldRevision = db.query(
                SubtitleDbHelper.TABLE,
                arrayOf(SubtitleDbHelper.COL_REVISION),
                "${SubtitleDbHelper.COL_SESSION_ID}=? AND ${SubtitleDbHelper.COL_SEGMENT_ID}=?",
                arrayOf(segment.token.sessionId.value, segment.id.value),
                null, null, null
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
            if (oldRevision != null && oldRevision >= segment.revision) {
                outcome = CommitOutcome.ALREADY_CURRENT
            } else {
                val values = ContentValues().apply {
                    put(SubtitleDbHelper.COL_SESSION_ID, segment.token.sessionId.value)
                    put(SubtitleDbHelper.COL_MEDIA_KEY, segment.token.mediaKey.value)
                    put(SubtitleDbHelper.COL_EPOCH, segment.token.epoch)
                    put(SubtitleDbHelper.COL_SEGMENT_ID, segment.id.value)
                    put(SubtitleDbHelper.COL_SEQUENCE, segment.sequence)
                    put(SubtitleDbHelper.COL_REVISION, segment.revision)
                    put(SubtitleDbHelper.COL_SOURCE, segment.sourceText)
                    put(SubtitleDbHelper.COL_TRANSLATION, segment.translatedText)
                    put(SubtitleDbHelper.COL_FIRST_AUDIO_MS, segment.firstAudioTimestampMs)
                    put(SubtitleDbHelper.COL_LAST_AUDIO_MS, segment.lastAudioTimestampMs)
                }
                db.insertWithOnConflict(
                    SubtitleDbHelper.TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE
                )
                outcome = if (oldRevision == null) CommitOutcome.INSERTED else CommitOutcome.UPDATED
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return outcome
    }

    override fun loadCommitted(sessionId: SessionId): List<SubtitleSegment> {
        val result = mutableListOf<SubtitleSegment>()
        helper.readableDatabase.query(
            SubtitleDbHelper.TABLE,
            null,
            "${SubtitleDbHelper.COL_SESSION_ID}=?",
            arrayOf(sessionId.value),
            null, null,
            "${SubtitleDbHelper.COL_SEQUENCE} ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val token = SessionToken(
                    sessionId = SessionId(cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SESSION_ID))),
                    epoch = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_EPOCH)),
                    mediaKey = MediaKey(cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_MEDIA_KEY))),
                )
                result += SubtitleSegment(
                    id = SegmentId(cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SEGMENT_ID))),
                    token = token,
                    sequence = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SEQUENCE)),
                    revision = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_REVISION)),
                    sourceText = cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SOURCE)),
                    translatedText = cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_TRANSLATION)),
                    status = SegmentStatus.COMMITTED,
                    firstAudioTimestampMs = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_FIRST_AUDIO_MS)),
                    lastAudioTimestampMs = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_LAST_AUDIO_MS)),
                )
            }
        }
        return result
    }

    override fun loadMediaHistory(mediaKey: MediaKey): List<SubtitleSegment> {
        val result = mutableListOf<SubtitleSegment>()
        helper.readableDatabase.query(
            SubtitleDbHelper.TABLE,
            null,
            "${SubtitleDbHelper.COL_MEDIA_KEY}=?",
            arrayOf(mediaKey.value),
            null, null,
            "${SubtitleDbHelper.COL_EPOCH} ASC, ${SubtitleDbHelper.COL_SEQUENCE} ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val sessionId = SessionId(cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SESSION_ID)))
                val token = SessionToken(
                    sessionId = sessionId,
                    epoch = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_EPOCH)),
                    mediaKey = mediaKey,
                )
                result += SubtitleSegment(
                    id = SegmentId(cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SEGMENT_ID))),
                    token = token,
                    sequence = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SEQUENCE)),
                    revision = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_REVISION)),
                    sourceText = cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_SOURCE)),
                    translatedText = cursor.getString(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_TRANSLATION)),
                    status = SegmentStatus.COMMITTED,
                    firstAudioTimestampMs = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_FIRST_AUDIO_MS)),
                    lastAudioTimestampMs = cursor.getLong(cursor.getColumnIndexOrThrow(SubtitleDbHelper.COL_LAST_AUDIO_MS)),
                )
            }
        }
        return result
    }

    override fun clearMediaHistory(mediaKey: MediaKey) {
        helper.writableDatabase.delete(
            SubtitleDbHelper.TABLE,
            "${SubtitleDbHelper.COL_MEDIA_KEY}=?",
            arrayOf(mediaKey.value)
        )
    }

    override fun clearAllHistory() {
        helper.writableDatabase.delete(SubtitleDbHelper.TABLE, null, null)
    }

    private class SubtitleDbHelper(context: Context) :
        SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE $TABLE (
                    $COL_SESSION_ID TEXT NOT NULL,
                    $COL_MEDIA_KEY TEXT NOT NULL,
                    $COL_EPOCH INTEGER NOT NULL,
                    $COL_SEGMENT_ID TEXT NOT NULL,
                    $COL_SEQUENCE INTEGER NOT NULL,
                    $COL_REVISION INTEGER NOT NULL,
                    $COL_SOURCE TEXT NOT NULL,
                    $COL_TRANSLATION TEXT NOT NULL,
                    $COL_FIRST_AUDIO_MS INTEGER NOT NULL,
                    $COL_LAST_AUDIO_MS INTEGER NOT NULL,
                    PRIMARY KEY ($COL_SESSION_ID, $COL_SEGMENT_ID)
                )"""
            )
            db.execSQL("CREATE INDEX subtitle_media_idx ON $TABLE ($COL_MEDIA_KEY)")
            db.execSQL("CREATE INDEX subtitle_session_sequence_idx ON $TABLE ($COL_SESSION_ID, $COL_SEQUENCE)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Schema migrations are additive and versioned; never discard committed history.
        }

        companion object {
            const val DATABASE_NAME = "simulsub_history.db"
            const val DATABASE_VERSION = 1
            const val TABLE = "subtitle_segments"
            const val COL_SESSION_ID = "session_id"
            const val COL_MEDIA_KEY = "media_key"
            const val COL_EPOCH = "epoch"
            const val COL_SEGMENT_ID = "segment_id"
            const val COL_SEQUENCE = "sequence_no"
            const val COL_REVISION = "revision"
            const val COL_SOURCE = "source_text"
            const val COL_TRANSLATION = "translated_text"
            const val COL_FIRST_AUDIO_MS = "first_audio_ms"
            const val COL_LAST_AUDIO_MS = "last_audio_ms"
        }
    }
}
