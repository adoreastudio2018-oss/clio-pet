package com.clio.petapp

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 대화 메시지 한 건. role은 "user" 또는 "assistant" (OpenAI 호환 형식).
 * provider는 assistant 응답을 만든 두뇌 표시 이름 (0.7.1, 예: "로컬", "라온").
 * null이면 0.7.1 이전 기록 — 화면에는 "알 수 없음"으로 표시한다.
 */
data class ChatMessage(
    val role: String,
    val content: String,
    val ts: Long,
    val provider: String? = null
)

/**
 * 대화 히스토리 로컬 저장소 (2주차). 프레임워크 SQLite만 사용.
 * 앱을 재시작해도 대화가 유지되고, 설정에서 전체 삭제할 수 있다.
 */
class ChatDb(ctx: Context) :
    SQLiteOpenHelper(ctx, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE messages (" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "role TEXT NOT NULL, " +
                "content TEXT NOT NULL, " +
                "ts INTEGER NOT NULL, " +
                "provider TEXT)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // 0.7.1: 응답자(두뇌) 표시용 provider 컬럼 추가. 기존 행은 NULL → "알 수 없음"
            db.execSQL("ALTER TABLE messages ADD COLUMN provider TEXT")
        }
    }

    fun insert(role: String, content: String, provider: String? = null) {
        val values = ContentValues().apply {
            put("role", role)
            put("content", content)
            put("ts", System.currentTimeMillis())
            if (provider != null) put("provider", provider)
        }
        writableDatabase.insert("messages", null, values)
    }

    /** 전체 히스토리 (오래된 순) */
    fun loadAll(): List<ChatMessage> = query(limit = -1)

    /** 최근 N턴 (사용자+펫 쌍 기준 최대 2N건, 오래된 순) — API 맥락 전송용 */
    fun loadRecentTurns(turns: Int): List<ChatMessage> {
        val recent = query(limit = turns * 2, descending = true)
        return recent.reversed()
    }

    fun clearAll() {
        writableDatabase.delete("messages", null, null)
    }

    private fun query(limit: Int, descending: Boolean = false): List<ChatMessage> {
        val result = mutableListOf<ChatMessage>()
        val order = if (descending) "_id DESC" else "_id ASC"
        val limitClause = if (limit > 0) limit.toString() else null
        readableDatabase.query(
            "messages", arrayOf("role", "content", "ts", "provider"),
            null, null, null, null, order, limitClause
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    ChatMessage(
                        role = cursor.getString(0),
                        content = cursor.getString(1),
                        ts = cursor.getLong(2),
                        provider = if (cursor.isNull(3)) null else cursor.getString(3)
                    )
                )
            }
        }
        return result
    }

    companion object {
        private const val DB_NAME = "chat.db"
        private const val DB_VERSION = 2
    }
}
