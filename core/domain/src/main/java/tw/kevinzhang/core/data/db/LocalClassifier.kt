package tw.kevinzhang.core.data.db

import tw.kevinzhang.core.data.classification.*
import tw.kevinzhang.core.data.model.ClassificationLearningExample
import tw.kevinzhang.core.data.model.ClassificationLearningToken
import tw.kevinzhang.core.data.model.ClassificationLocalEvidence
import tw.kevinzhang.core.data.model.Transfer

/** Same-merchant learning and history over the shared tables; hosts only decide how to open a snapshot. */
class LocalClassifier(private val dao: LocalClassificationDao) {
    suspend fun sourceManifestId(extensionId: String): String? = dao.extension(extensionId)?.manifestId

    suspend fun evidence(id: String): ClassificationLocalEvidence? = dao.evidence(id)

    suspend fun refreshExamples() {
        dao.pruneExamples()
        dao.pruneTokens()
        var after = ""
        while (true) {
            val page = dao.manualPage(after, 250)
            if (page.isEmpty()) break
            for (row in page) {
                val old = dao.example(row.transfer.id)
                val features = featuresOf(row.transfer)
                val seq = old?.takeIf { it.categoryId == row.learningCategoryId }?.correctionSequence ?: 0
                val next = ClassificationLearningExample(row.transfer.id, row.learningCategoryId, features.accountId,
                    features.direction, features.identity, features.transactionType, bigrams(features.identity).size, seq)
                if (next != old) {
                    dao.putExample(next)
                    dao.deleteTokens(next.transferId)
                    dao.putTokens(bigrams(features.identity).map { ClassificationLearningToken(it, next.transferId) })
                }
            }
            after = page.last().transfer.id
        }
    }

    suspend fun learned(t: Transfer): LocalCategoryChoice? {
        val f = featuresOf(t)
        if (f.identity.isEmpty()) return null
        return chooseLearned(f, dao.exact(f.identity, f.direction, f.accountId, f.transactionType).map { it.sample() })
    }
    suspend fun history(t: Transfer): LocalCategoryChoice? {
        val f = featuresOf(t)
        val tokens = bigrams(f.identity).toList()
        if (tokens.isEmpty()) return null
        return chooseHistory(f, dao.similar(tokens, tokens.size, f.direction).map { it.sample() })
    }
    suspend fun ownedAccounts(): List<OwnedBankAccount> = dao.ownedAccounts().mapNotNull { account ->
        val bank = normalizeBankIdentity(account.bankId)
            ?: normalizeBankIdentity(dao.extension(account.extensionId)?.manifestId) ?: return@mapNotNull null
        OwnedBankAccount(account.id, bank, account.accountNo ?: return@mapNotNull null)
    }
}
