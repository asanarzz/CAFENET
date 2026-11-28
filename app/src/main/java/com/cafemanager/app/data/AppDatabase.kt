package com.cafemanager.app.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "customers", indices = [Index("mobile"), Index("nationalId")])
data class Customer(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val firstName: String,
    val lastName: String,
    val fatherName: String = "",
    val nationalId: String = "",
    val mobile: String = "",
    val phone: String = "",
    @ColumnInfo(defaultValue = "''") val cityCode: String = "",
    @ColumnInfo(defaultValue = "''") val birthCity: String = "",
    @ColumnInfo(defaultValue = "''") val idIssueCity: String = "",
    @ColumnInfo(defaultValue = "''") val idIssueDate: String = "",
    @ColumnInfo(defaultValue = "''") val idSerialLetter: String = "",
    @ColumnInfo(defaultValue = "''") val idSerialSeries: String = "",
    @ColumnInfo(defaultValue = "''") val idSerialNumber: String = "",
    @ColumnInfo(defaultValue = "''") val job: String = "",
    @ColumnInfo(defaultValue = "''") val education: String = "",
    @ColumnInfo(defaultValue = "''") val iban: String = "",
    @ColumnInfo(defaultValue = "''") val bankName: String = "",
    @ColumnInfo(defaultValue = "''") val bankBranch: String = "",
    @ColumnInfo(defaultValue = "''") val branchCode: String = "",
    @ColumnInfo(defaultValue = "''") val eitaaId: String = "",
    val birthDate: String = "",
    val address: String = "",
    val postalCode: String = "",
    val notes: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null
)

@Entity(tableName = "activity_log")
data class ActivityEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: String,
    val message: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Dao
interface CustomerDao {
    @Query(
        "SELECT * FROM customers WHERE deletedAt IS NULL AND (" +
            "firstName LIKE '%' || :q || '%' OR lastName LIKE '%' || :q || '%' OR " +
            "mobile LIKE '%' || :q || '%' OR nationalId LIKE '%' || :q || '%') " +
            "ORDER BY lastName, firstName"
    )
    fun search(q: String): Flow<List<Customer>>

    @Query("SELECT COUNT(*) FROM customers WHERE deletedAt IS NULL")
    fun count(): Flow<Int>

    @Query("SELECT * FROM customers WHERE id = :id")
    suspend fun get(id: Long): Customer?

    @Insert suspend fun insert(c: Customer): Long
    @Update suspend fun update(c: Customer)

    @Query("UPDATE customers SET deletedAt = :t WHERE id = :id")
    suspend fun trash(id: Long, t: Long)
}

@Dao
interface ActivityDao {
    @Insert suspend fun insert(e: ActivityEntry)

    @Query("SELECT * FROM activity_log ORDER BY createdAt DESC LIMIT :n")
    fun recent(n: Int): Flow<List<ActivityEntry>>
}

@Database(
    entities = [
        Customer::class, ActivityEntry::class, Service::class, Invoice::class,
        InvoiceItem::class, Txn::class, Debt::class, CashDay::class, CustomerPassword::class,
        SmsContact::class, SmsOutbox::class
    ],
    version = 6,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun customers(): CustomerDao
    abstract fun activity(): ActivityDao
    abstract fun services(): ServiceDao
    abstract fun invoices(): InvoiceDao
    abstract fun txns(): TxnDao
    abstract fun debts(): DebtDao
    abstract fun cash(): CashDao
    abstract fun passwords(): PasswordDao
    abstract fun smsContacts(): SmsContactDao
    abstract fun smsOutbox(): SmsOutboxDao

    companion object {
        @Volatile private var inst: AppDatabase? = null
        fun get(ctx: Context): AppDatabase = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(ctx.applicationContext, AppDatabase::class.java, "cafe_manager.db")
                .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6).fallbackToDestructiveMigration().build().also { inst = it }
        }
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE customers ADD COLUMN cityCode TEXT NOT NULL DEFAULT ''")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        listOf("birthCity", "idIssueCity", "idIssueDate", "idSerialLetter", "idSerialSeries", "idSerialNumber", "job", "education", "iban", "bankName", "bankBranch", "branchCode", "eitaaId").forEach { col ->
            db.execSQL("ALTER TABLE customers ADD COLUMN " + col + " TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL("CREATE TABLE IF NOT EXISTS `customer_passwords` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `customerId` INTEGER NOT NULL, `system` TEXT NOT NULL, `username` TEXT NOT NULL, `password` TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_customer_passwords_customerId` ON `customer_passwords` (`customerId`)")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `sms_contacts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `mobile` TEXT NOT NULL)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_sms_contacts_mobile` ON `sms_contacts` (`mobile`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `sms_outbox` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `batchId` INTEGER NOT NULL, `name` TEXT NOT NULL, `mobile` TEXT NOT NULL, `text` TEXT NOT NULL, `status` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sms_outbox_batchId` ON `sms_outbox` (`batchId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sms_outbox_status` ON `sms_outbox` (`status`)")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sms_outbox ADD COLUMN batchNo INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE sms_outbox ADD COLUMN sentAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE sms_outbox ADD COLUMN error TEXT NOT NULL DEFAULT ''")
    }
}
