package tw.kevinzhang.core.data.db

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import tw.kevinzhang.core.data.model.*

@RunWith(RobolectricTestRunner::class)
class Migration34To35Test {
    @Test fun upgradeKeepsAnnotationsAndAddsMerchantMemoryThatFollowsCategoryDeletion() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "ai-identity-migration.db"
        context.deleteDatabase(name)
        try {
            val old = Room.databaseBuilder(context, MoneylookDatabase::class.java, name).allowMainThreadQueries().build()
            old.categoryDao().upsert(Category("keep", "保留分類", "#607D8B"))
            old.transferAnnotationDao().upsert(TransferAnnotation("manual", "e", "keep", "保留備註", AssignmentSource.MANUAL))
            val sql = old.openHelper.writableDatabase
            sql.execSQL("DROP TABLE ai_identity_decisions")
            sql.version = 34
            old.close()
            val migrated = Room.databaseBuilder(context, MoneylookDatabase::class.java, name).allowMainThreadQueries()
                .addMigrations(MIGRATION_34_35).build()
            try {
                assertEquals("保留備註", migrated.transferAnnotationDao().getByTransferIds(listOf("manual")).single().note)
                val dao = migrated.aiClassificationDao()
                dao.putIdentityDecision(AiIdentityDecision("全家", -1, "keep"))
                dao.putIdentityDecision(AiIdentityDecision("轉帳支取", -1, null))
                assertEquals(2, dao.identityDecisionCount())
                migrated.openHelper.writableDatabase.execSQL("DELETE FROM categories WHERE id='keep'")
                assertNull(dao.identityDecision("全家", -1))
                assertNotNull(dao.identityDecision("轉帳支取", -1))
            } finally { migrated.close() }
        } finally { context.deleteDatabase(name) }
    }
}
