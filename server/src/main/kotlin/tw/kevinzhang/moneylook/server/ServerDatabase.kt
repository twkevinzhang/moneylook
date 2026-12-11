package tw.kevinzhang.moneylook.server

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.Upsert
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import tw.kevinzhang.core.data.db.AccountDao
import tw.kevinzhang.core.data.db.AssetKindConverters
import tw.kevinzhang.core.data.db.AutoCategoryRuleDao
import tw.kevinzhang.core.data.db.AutoCategoryRuleSetDao
import tw.kevinzhang.core.data.db.CategoryDao
import tw.kevinzhang.core.data.db.LocalClassificationDao
import tw.kevinzhang.core.data.db.ClassificationConverters
import tw.kevinzhang.core.data.db.TagDao
import tw.kevinzhang.core.data.db.TransferAnnotationDao
import tw.kevinzhang.core.data.db.TransferDao
import tw.kevinzhang.core.data.db.SyncResultDao
import tw.kevinzhang.core.data.db.TransferCursorStore
import tw.kevinzhang.core.data.model.Account
import tw.kevinzhang.core.data.model.AutoCategoryRule
import tw.kevinzhang.core.data.model.AutoCategoryRuleCondition
import tw.kevinzhang.core.data.model.AutoCategoryRuleSet
import tw.kevinzhang.core.data.model.AutoCategoryRuleTagCrossRef
import tw.kevinzhang.core.data.model.Category
import tw.kevinzhang.core.data.model.ClassificationFallbackRole
import tw.kevinzhang.core.data.model.ClassificationLearningClock
import tw.kevinzhang.core.data.model.ClassificationLearningExample
import tw.kevinzhang.core.data.model.ClassificationLearningToken
import tw.kevinzhang.core.data.model.ClassificationLocalEvidence
import tw.kevinzhang.core.data.model.Tag
import tw.kevinzhang.core.data.model.TransferAnnotation
import tw.kevinzhang.core.data.model.TransferAnnotationEvent
import tw.kevinzhang.core.data.model.TransferTagCrossRef
import tw.kevinzhang.core.data.model.ClassificationPending
import tw.kevinzhang.core.data.model.CredentialProfile
import tw.kevinzhang.core.data.model.CreditCardInstrument
import tw.kevinzhang.core.data.model.IngestionRun
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.core.data.model.SourceDocument
import tw.kevinzhang.core.data.model.Transfer
import tw.kevinzhang.core.data.model.TransferFieldObservation
import tw.kevinzhang.core.data.model.TransferIngestionEvent

/** The server's own file, built from the same entity and DAO declarations as Android. */
@Database(
    entities = [
        Account::class,
        Transfer::class,
        CreditCardInstrument::class,
        InstalledExtension::class,
        CredentialProfile::class,
        IngestionRun::class,
        TransferIngestionEvent::class,
        SourceDocument::class,
        TransferFieldObservation::class,
        ClassificationPending::class,
        Category::class,
        Tag::class,
        TransferAnnotation::class,
        TransferAnnotationEvent::class,
        TransferTagCrossRef::class,
        AutoCategoryRule::class,
        AutoCategoryRuleSet::class,
        AutoCategoryRuleCondition::class,
        AutoCategoryRuleTagCrossRef::class,
        ClassificationLearningExample::class,
        ClassificationLearningToken::class,
        ClassificationLearningClock::class,
        ClassificationFallbackRole::class,
        ClassificationLocalEvidence::class,
        ExtensionRepo::class,
    ],
    version = 3,
    exportSchema = true,
)
@TypeConverters(AssetKindConverters::class, ClassificationConverters::class)
abstract class ServerDatabase : RoomDatabase() {
    abstract fun syncResultDao(): SyncResultDao
    abstract fun transferCursorStore(): TransferCursorStore
    abstract fun serverDao(): ServerDao
    abstract fun categoryDao(): CategoryDao
    abstract fun tagDao(): TagDao
    abstract fun transferDao(): TransferDao
    abstract fun accountDao(): AccountDao
    abstract fun annotationDao(): TransferAnnotationDao
    abstract fun ruleDao(): AutoCategoryRuleDao
    abstract fun ruleSetDao(): AutoCategoryRuleSetDao
    abstract fun localClassificationDao(): LocalClassificationDao

    companion object {
        fun open(file: Path): ServerDatabase =
            Room.databaseBuilder<ServerDatabase>(name = file.toAbsolutePath().toString())
                .setDriver(BundledSQLiteDriver())
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .addCallback(object : Callback() {
                    override fun onCreate(connection: SQLiteConnection) = seedDefaultRepo(connection)
                })
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
    }
}

/** A GitHub repository the user trusts to publish extensions; installs are only offered from these. */
@Entity(tableName = "extension_repos")
data class ExtensionRepo(@PrimaryKey val url: String, val addedAt: Long)

/** Method, status and URL of a captured response; the body is never loaded for a list. */
data class DocumentRow(val stage: String, val method: String, val url: String, val statusCode: Int?)

data class CardCount(val accountId: String, val count: Int)

@Dao
interface ServerDao {
    @Query("SELECT * FROM installed_extensions ORDER BY name")
    suspend fun extensions(): List<InstalledExtension>

    @Query("SELECT * FROM installed_extensions WHERE id = :id")
    suspend fun extension(id: String): InstalledExtension?

    @Upsert
    suspend fun upsertExtension(extension: InstalledExtension)

    /** Removes the profile with it: credential_profiles cascades from installed_extensions. */
    @Query("DELETE FROM installed_extensions WHERE id = :id")
    suspend fun deleteExtension(id: String)

    @Query("SELECT * FROM extension_repos ORDER BY addedAt, url")
    suspend fun repos(): List<ExtensionRepo>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addRepo(repo: ExtensionRepo)

    @Query("DELETE FROM extension_repos WHERE url = :url")
    suspend fun deleteRepo(url: String)

    @Query("SELECT * FROM credential_profiles")
    suspend fun profiles(): List<CredentialProfile>

    @Query("SELECT * FROM credential_profiles WHERE extensionId = :id")
    suspend fun profile(id: String): CredentialProfile?

    @Upsert
    suspend fun upsertProfile(profile: CredentialProfile)

    @Query("DELETE FROM credential_profiles WHERE extensionId = :id")
    suspend fun deleteProfile(id: String)

    @Query("UPDATE credential_profiles SET lastRunAt = :at, lastRunStatus = :status WHERE extensionId = :id")
    suspend fun updateLastRun(id: String, at: Long, status: String)

    @Query("SELECT * FROM accounts ORDER BY kind, accountName")
    suspend fun accounts(): List<Account>

    @Query("SELECT accountId, COUNT(*) AS count FROM credit_card_instruments GROUP BY accountId")
    suspend fun cardCounts(): List<CardCount>

    @Query("SELECT * FROM credit_card_instruments WHERE accountId = :accountId ORDER BY lastFour")
    suspend fun cards(accountId: String): List<CreditCardInstrument>

    @Query("SELECT * FROM ingestion_runs WHERE extensionId = :extensionId ORDER BY startedAt DESC LIMIT :limit OFFSET :offset")
    suspend fun runs(extensionId: String, limit: Int, offset: Int): List<IngestionRun>

    @Query("SELECT COUNT(*) FROM ingestion_runs WHERE extensionId = :extensionId")
    suspend fun runCount(extensionId: String): Int

    @Query("SELECT * FROM ingestion_runs WHERE id = :id")
    suspend fun run(id: String): IngestionRun?

    @Query("SELECT stage, method, url, statusCode FROM source_documents WHERE runId = :runId ORDER BY capturedAt")
    suspend fun documents(runId: String): List<DocumentRow>

    @Query("DELETE FROM auto_category_rules")
    suspend fun deleteAllRules()

    @Query("DELETE FROM auto_category_rule_sets")
    suspend fun deleteAllRuleSets()

    @Query("DELETE FROM categories")
    suspend fun deleteAllCategories()

    @Query("DELETE FROM tags")
    suspend fun deleteAllTags()

    @Query("DELETE FROM transfer_tag_cross_refs")
    suspend fun deleteAllTagAssignments()

    @Query("SELECT COUNT(*) FROM transfers WHERE extensionId = :extensionId")
    suspend fun transferCount(extensionId: String): Int
}
