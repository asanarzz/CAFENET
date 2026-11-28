package com.cafemanager.app.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** مخاطب ذخیره‌شده برای پیامک گروهی (جدا از مشتریان). شماره یکتاست. */
@Entity(tableName = "sms_contacts", indices = [Index(value = ["mobile"], unique = true)])
data class SmsContact(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val mobile: String
)

/** صف ارسال پیامک: هر ردیف یک گیرنده. وضعیت‌ها در SmsStatus. */
@Entity(tableName = "sms_outbox", indices = [Index("batchId"), Index("status")])
data class SmsOutbox(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val batchId: Long,
    val name: String,
    val mobile: String,
    val text: String,
    val status: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0") val batchNo: Int = 0,   // شماره‌ی دسته (۱، ۲، …)
    @ColumnInfo(defaultValue = "0") val sentAt: Long = 0,   // زمان تحویل به سیستم پیامک
    @ColumnInfo(defaultValue = "''") val error: String = "" // علت ناموفق بودن
)

object SmsStatus {
    const val PENDING = 0    // در انتظار
    const val SUBMITTED = 1  // به سیستم پیامک داده شد، منتظر نتیجه
    const val SENT = 2       // ارسال شد
    const val FAILED = 3     // ناموفق
    const val CANCELLED = 4  // لغو شد
}

@Dao
interface SmsContactDao {
    @Query("SELECT * FROM sms_contacts")
    fun all(): Flow<List<SmsContact>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(list: List<SmsContact>)

    @Query("DELETE FROM sms_contacts WHERE mobile IN (:mobiles)")
    suspend fun deleteByMobiles(mobiles: List<String>)
}

@Dao
interface SmsOutboxDao {
    @Insert
    suspend fun insertAll(list: List<SmsOutbox>)

    @Query("SELECT * FROM sms_outbox WHERE status = 0 ORDER BY id LIMIT 1")
    suspend fun nextPending(): SmsOutbox?

    @Query("UPDATE sms_outbox SET status = :s WHERE id = :id")
    suspend fun setStatus(id: Long, s: Int)

    @Query("UPDATE sms_outbox SET status = 1, sentAt = :t, error = '' WHERE id = :id")
    suspend fun markSubmitted(id: Long, t: Long)

    @Query("UPDATE sms_outbox SET status = 3, error = :e WHERE id = :id")
    suspend fun markFailed(id: Long, e: String)

    @Query("SELECT MAX(batchId) FROM sms_outbox")
    suspend fun lastBatchId(): Long?

    @Query("SELECT COUNT(*) FROM sms_outbox WHERE batchId = :b")
    suspend fun total(b: Long): Int

    @Query("SELECT COUNT(*) FROM sms_outbox WHERE batchId = :b AND status <> 0")
    suspend fun processed(b: Long): Int

    @Query("SELECT * FROM sms_outbox WHERE batchId = (SELECT MAX(batchId) FROM sms_outbox) ORDER BY id")
    fun lastBatch(): Flow<List<SmsOutbox>>

    @Query("UPDATE sms_outbox SET status = 4 WHERE status = 0")
    suspend fun cancelPending()

    @Query("UPDATE sms_outbox SET status = 0, error = '', sentAt = 0 WHERE status = 3 AND batchId = (SELECT MAX(batchId) FROM sms_outbox)")
    suspend fun retryFailed()

    @Query("DELETE FROM sms_outbox WHERE createdAt < :t")
    suspend fun deleteOlder(t: Long)
}
