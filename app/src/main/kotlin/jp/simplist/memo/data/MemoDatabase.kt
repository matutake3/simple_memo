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
                val diag = jp.simplist.memo.diagnostic.DiagnosticLogger.peek()
                diag?.log("db_migrate_start", "from" to 1, "to" to 2)
                try {
                    db.execSQL("ALTER TABLE memos ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE memos ADD COLUMN remindAt INTEGER")
                } catch (e: Exception) {
                    diag?.logError("db_migrate_fail", e, "from" to 1, "to" to 2)
                    throw e
                }
                diag?.log("db_migrate_done", "from" to 1, "to" to 2)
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
                .openHelperFactory(CorruptionLoggingFactory())
                .addCallback(object : RoomDatabase.Callback() {
                    // 新しく作られた = 初回起動か、データが消えた後。「メモが全部消えた」報告の決め手。
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        jp.simplist.memo.diagnostic.DiagnosticLogger.peek()?.log("db_created", "to" to 2)
                        // 再作成された DB はタグもテンプレも 0 件。presetsSeeded が true のままだと
                        // 二度と入らなかった (壊れて再作成された端末でタグ・テンプレが空のまま)。
                        AppSettings.get(context.applicationContext).presetsSeeded = false
                    }
                })
                .build()
                .also { INSTANCE = it }
        }

        /**
         * SQLite が DB を壊れていると判断すると、既定の処理はファイルを消して作り直す
         * (メモは全部消える)。Room はこの瞬間を外に出さないので、報告には `db_created` だけが
         * 残り「データの消去」と区別できなかった。消される直前に 1 行残す。
         */
        private class CorruptionLoggingFactory(
            private val delegate: androidx.sqlite.db.SupportSQLiteOpenHelper.Factory =
                androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory(),
        ) : androidx.sqlite.db.SupportSQLiteOpenHelper.Factory {
            override fun create(
                configuration: androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration,
            ): androidx.sqlite.db.SupportSQLiteOpenHelper {
                val cb = configuration.callback
                val wrapped = object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(cb.version) {
                    override fun onConfigure(db: androidx.sqlite.db.SupportSQLiteDatabase) = cb.onConfigure(db)
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = cb.onCreate(db)
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                        cb.onUpgrade(db, oldVersion, newVersion)
                    override fun onDowngrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                        cb.onDowngrade(db, oldVersion, newVersion)
                    override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) = cb.onOpen(db)
                    override fun onCorruption(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        runCatching {
                            val f = configuration.context.getDatabasePath(configuration.name ?: DB_NAME)
                            jp.simplist.memo.diagnostic.DiagnosticLogger.peek()?.let {
                                it.log("db_corrupt", "kb" to f.length() / 1024,
                                    "wal_kb" to java.io.File(f.path + "-wal").length() / 1024,
                                    "action" to "deleted_by_sqlite")
                                it.flushNow()
                            }
                        }
                        cb.onCorruption(db)
                    }
                }
                return delegate.create(
                    androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                        .name(configuration.name)
                        .callback(wrapped)
                        .noBackupDirectory(configuration.useNoBackupDirectory)
                        .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                        .build(),
                )
            }
        }
    }
}
