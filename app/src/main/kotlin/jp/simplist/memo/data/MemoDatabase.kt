package jp.simplist.memo.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [Memo::class, ChecklistItem::class, Tag::class, Template::class],
    version = 2,
    exportSchema = false,
)
@TypeConverters(Converters::class)
abstract class MemoDatabase : RoomDatabase() {

    abstract fun memoDao(): MemoDao
    abstract fun checklistDao(): ChecklistDao
    abstract fun tagDao(): TagDao
    abstract fun templateDao(): TemplateDao

    companion object {
        private const val DB_NAME = "memos.db"

        @Volatile private var INSTANCE: MemoDatabase? = null

        /** v2 (1.0.8): pin + reminder columns on memos. Existing rows get "not pinned, no reminder". */
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE memos ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memos ADD COLUMN remindAt INTEGER")
            }
        }

        fun get(context: Context): MemoDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(
                context.applicationContext,
                MemoDatabase::class.java,
                DB_NAME,
            )
                // 破壊的マイグレーション禁止 (シリーズ規約)。スキーマ変更は MIGRATION_n_n+1 で。
                .addMigrations(MIGRATION_1_2)
                .build()
                .also { INSTANCE = it }
        }
    }
}
